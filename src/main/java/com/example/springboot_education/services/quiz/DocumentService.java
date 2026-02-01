package com.example.springboot_education.services.quiz;

import com.example.springboot_education.dtos.quiz.QuestionResponse;
import com.example.springboot_education.dtos.quiz.teacher.QuestionTeacherDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.types.*;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class DocumentService {

    private final Client client;
    private final ObjectMapper objectMapper;

    public DocumentService(Client client, ObjectMapper objectMapper) {
        this.client = client;
        this.objectMapper = objectMapper;
    }

    @Value("${GEMINI_MODEL:gemini-2.5-flash}")
    private String model;

    private static final int MAX_PAGES = 200;
    private static final int MAX_CHARS_PER_CHUNK = 12000;
    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;

    // Public API
    public QuestionResponse processFile(MultipartFile file) throws IOException {
        validateFile(file);

        String ext = getExtension(file);
        String text;
        switch (ext) {
            case "pdf" -> text = extractTextFromPdf(file);
            case "txt" -> text = new String(file.getBytes(), StandardCharsets.UTF_8);
            default -> throw new IllegalArgumentException("Chỉ hỗ trợ PDF hoặc TXT.");
        }

        if (text == null || text.isBlank()) {
            throw new IOException("Không thể trích xuất văn bản từ file (PDF rỗng hoặc là bản scan/ảnh).");
        }

        System.out.println("🔥 Full extracted text (first 500 chars):\n" + text.substring(0, Math.min(500, text.length())));
        return extractQuestionsFromTextChunkedDebug(text);
    }

    // ====== PDF extraction ======
    private String extractTextFromPdf(MultipartFile file) throws IOException {
        try (PDDocument document = PDDocument.load(file.getInputStream())) {
            if (document.isEncrypted()) {
                throw new IOException("PDF đang được mã hóa (encrypted) — không thể trích xuất văn bản.");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setStartPage(1);
            stripper.setEndPage(Math.min(document.getNumberOfPages(), MAX_PAGES));

            String raw = stripper.getText(document);
            String cleaned = cleanPdfText(raw);
            if (cleaned.isBlank()) {
                throw new IOException("Không tìm thấy văn bản trong PDF (có thể PDF là bản scan/ảnh).");
            }
            return cleaned;
        } catch (IOException e) {
            throw new IOException("Lỗi khi đọc file PDF: " + e.getMessage(), e);
        }
    }

    private String cleanPdfText(String input) {
        if (input == null) return "";
        String s = input.replace("\u00AD", "")
                        .replace("\u200B", "")
                        .replace("\uFEFF", "")
                        .replace("ﬁ","fi").replace("ﬂ","fl")
                        .replaceAll("([\\p{L}\\p{N}])\\-\\R([\\p{L}\\p{N}])","$1$2")
                        .replace("\r\n","\n").replace("\r","\n")
                        .replaceAll("[ \\t\\x0B\\f]+"," ");

        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String ln = line.trim();
            if (!ln.isEmpty()) out.append(ln).append("\n");
        }
        return out.toString().trim();
    }

    // ====== Chunking & LLM calls (PHẦN QUAN TRỌNG ĐÃ SỬA) ======
    private QuestionResponse extractQuestionsFromTextChunkedDebug(String fullText) {
        List<String> chunks = splitForModel(fullText, MAX_CHARS_PER_CHUNK);
        List<QuestionResponse> partials = new ArrayList<>();

        System.out.println("⚡ Bắt đầu xử lý " + chunks.size() + " phần (chunks)...");

        for (int i = 0; i < chunks.size(); i++) {
            String chunk = chunks.get(i);
            
            // Gọi hàm xử lý từng phần
            QuestionResponse r = extractQuestionsFromTextSingleChunkDebug(chunk, i + 1, chunks.size());
            partials.add(r);

            // ✅ SỬA 2: Thêm thời gian nghỉ (Delay) để tránh lỗi 429
            // Flash Free Limit: ~15 request/phút => 60s/15 = 4s/request
            if (i < chunks.size() - 1) { 
                try {
                    System.out.println("⏳ Đang nghỉ 4 giây để tránh Rate Limit của Google...");
                    Thread.sleep(4000); 
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        QuestionResponse merged = mergeQuestionResponses(partials);
        System.out.println("✅ Tổng hợp xong: " + merged.getQuestions().size() + " câu hỏi.");
        return merged;
    }

    private List<String> splitForModel(String text, int maxChars) {
        if (text.length() <= maxChars) return List.of(text);

        List<String> parts = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + maxChars);
            if (end < text.length()) {
                int lastNewline = text.lastIndexOf('\n', end);
                if (lastNewline > start + maxChars * 0.6) end = lastNewline + 1;
            }
            parts.add(text.substring(start, end));
            start = end;
        }
        return parts;
    }

    // ✅ SỬA 3: Thêm cơ chế Retry (Thử lại) khi gặp lỗi 429
    private QuestionResponse extractQuestionsFromTextSingleChunkDebug(String textChunk, int idx, int total) {
        int maxRetries = 3;
        int attempt = 0;

        while (attempt < maxRetries) {
            try {
                // --- Cấu hình AI (Giữ nguyên logic cũ) ---
                String systemInstruction = "Bạn là AI chuyên trích xuất câu hỏi trắc nghiệm từ PDF/TXT...";

                Schema optionSchema = Schema.builder()
                        .type(Type.Known.OBJECT)
                        .properties(Map.of(
                                "optionLabel", Schema.builder().type(Type.Known.STRING).build(),
                                "optionText",  Schema.builder().type(Type.Known.STRING).build()
                        ))
                        .required(List.of("optionLabel", "optionText"))
                        .build();

                Schema questionSchema = Schema.builder()
                        .type(Type.Known.OBJECT)
                        .properties(Map.of(
                                "questionType", Schema.builder().type(Type.Known.STRING)
                                        .enum_(List.of("ONE_CHOICE","MULTI_CHOICE","TRUE_FALSE","FILL_BLANK")).build(),
                                "questionText",  Schema.builder().type(Type.Known.STRING).build(),
                                "score",         Schema.builder().type(Type.Known.NUMBER).default_(1).build(),
                                "correctOptions", Schema.builder().type(Type.Known.STRING).nullable(true).build(),
                                "options",       Schema.builder().type(Type.Known.ARRAY).items(optionSchema).build(),
                                "correctAnswerTexts", Schema.builder().type(Type.Known.ARRAY)
                                        .items(Schema.builder().type(Type.Known.STRING).build()).nullable(true).build(),
                                "correctAnswerRegex", Schema.builder().type(Type.Known.STRING).nullable(true).build(),
                                "caseSensitive", Schema.builder().type(Type.Known.BOOLEAN).default_(false).build(),
                                "trimWhitespace", Schema.builder().type(Type.Known.BOOLEAN).default_(false).build()
                        ))
                        .required(List.of("questionType","questionText","options"))
                        .propertyOrdering(List.of(
                                "questionType","questionText","score","options",
                                "correctOptions","correctAnswerTexts","correctAnswerRegex",
                                "caseSensitive","trimWhitespace"
                        ))
                        .build();

                Schema responseSchema = Schema.builder()
                        .type(Type.Known.OBJECT)
                        .properties(Map.of(
                                "questions", Schema.builder().type(Type.Known.ARRAY).items(questionSchema).build()
                        ))
                        .required(List.of("questions"))
                        .build();

                GenerateContentConfig config = GenerateContentConfig.builder()
                        .systemInstruction(Content.builder()
                                .role("system")
                                .parts(List.of(Part.builder().text(systemInstruction).build()))
                                .build())
                        .responseMimeType("application/json")
                        .responseSchema(responseSchema)
                        .temperature(0.1f)
                        .topK(30f)
                        .topP(0.8f)
                        .build();

                String prompt = createPromptForChunk(textChunk, idx, total);

                // GỌI API
                GenerateContentResponse response = client.models.generateContent(model, prompt, config);
                String aiJson = response.text();

                System.out.println("🔥 AI raw output chunk " + idx + "/" + total + ":\n" + aiJson);

                QuestionResponse parsed = parseAiResponse(aiJson);
                applyFallbackCorrectOption(parsed.getQuestions());
                System.out.println("✅ Parsed questions chunk " + idx + ": " + parsed.getQuestions().size());

                return parsed; // Thành công -> Trả về kết quả ngay

            } catch (Exception e) {
                // Kiểm tra xem có phải lỗi 429 (Quota) không
                String errorMsg = e.getMessage();
                if (errorMsg != null && errorMsg.contains("429")) {
                    attempt++;
                    System.err.println("Gặp lỗi 429 (Quota) ở Chunk " + idx + ". Đang thử lại lần " + attempt + " sau 10 giây...");
                    try {
                        Thread.sleep(10000); // Đợi 10 giây rồi thử lại
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    // Lỗi khác (không phải 429) -> In lỗi và trả về list rỗng (hoặc throw tùy bạn)
                    e.printStackTrace();
                    return new QuestionResponse(Collections.emptyList());
                }
            }
        }
        
        System.err.println("❌ Đã thử lại 3 lần nhưng vẫn thất bại do quá tải ở chunk " + idx);
        return new QuestionResponse(Collections.emptyList());
    }

    private String createPromptForChunk(String text, int idx, int total) {
        return String.format("[PHẦN %d/%d] Trích xuất câu hỏi:\n%s", idx, total, text);
    }

    private QuestionResponse parseAiResponse(String aiResponse) {
        try {
            if (aiResponse == null || aiResponse.isBlank()) {
                return new QuestionResponse(Collections.emptyList());
            }
            return objectMapper.readValue(aiResponse, QuestionResponse.class);
        } catch (JsonProcessingException e) {
            try {
                String json = extractFirstJsonObject(aiResponse);
                if (json != null) {
                    return objectMapper.readValue(json, QuestionResponse.class);
                }
            } catch (Exception ignore) {}
            return new QuestionResponse(Collections.emptyList());
        }
    }

    private QuestionResponse mergeQuestionResponses(List<QuestionResponse> parts) {
        List<QuestionTeacherDTO> all = parts.stream()
                .filter(Objects::nonNull)
                .flatMap(r -> r.getQuestions() != null ? r.getQuestions().stream() : Stream.<QuestionTeacherDTO>empty())
                .collect(Collectors.toList());
        return new QuestionResponse(all);
    }

    // ====== Fallback correct option ======
    private void applyFallbackCorrectOption(List<QuestionTeacherDTO> questions) {
        if (questions == null) return;
        for (QuestionTeacherDTO q : questions) {
            if (q.getCorrectOptions() == null || q.getCorrectOptions().isEmpty()) {
                String fallback = extractCorrectOptionFallback(q.getQuestionText());
                q.setCorrectOptions(fallback);
            }
        }
    }

    private String extractCorrectOptionFallback(String text) {
        if (text == null) return null;
        Pattern p = Pattern.compile("Đáp án\\s*[:：]\\s*([A-D]|TRUE|FALSE)", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(text);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    // ====== Utils ======
    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("File rỗng hoặc không tồn tại.");
        if (file.getSize() > MAX_FILE_SIZE) throw new IllegalArgumentException("File vượt quá dung lượng cho phép (tối đa 10MB).");
        String ext = getExtension(file);
        if (!ext.equals("pdf") && !ext.equals("txt")) throw new IllegalArgumentException("Định dạng không hỗ trợ. Chỉ PDF/TXT.");
    }

    private String getExtension(MultipartFile file) {
        String name = file.getOriginalFilename();
        if (name == null || !name.contains(".")) return "";
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase();
    }

    private String extractFirstJsonObject(String s) {
        int braceCount = 0;
        int start = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') {
                if (braceCount == 0) start = i;
                braceCount++;
            } else if (c == '}') {
                braceCount--;
                if (braceCount == 0 && start >= 0) {
                    return s.substring(start, i + 1);
                }
            }
        }
        return null;
    }
}