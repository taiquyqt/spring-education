package com.example.springboot_education.controllers.quiz;

import com.example.springboot_education.dtos.quiz.AiQuizSettings;
import com.example.springboot_education.services.quiz.FileParseService;
import com.example.springboot_education.services.quiz.QuizGenService;
import com.example.springboot_education.untils.TextChunker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@RestController
@RequestMapping("/api/ai/quiz")
public class QuizGenController {

    private final FileParseService fileParseService;
    private final QuizGenService quizGenService;
    private final ObjectMapper om = new ObjectMapper();

    // 🔥 CẤU HÌNH: Giới hạn an toàn, không bao giờ yêu cầu AI quá 10 câu/lần
    private static final int MAX_QUESTIONS_PER_BATCH = 10;

    public QuizGenController(FileParseService fileParseService, QuizGenService quizGenService) {
        this.fileParseService = fileParseService;
        this.quizGenService = quizGenService;
    }

    @PostMapping(value = "/generate-from-file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> generateFromFile(
            @RequestPart("file") MultipartFile file,
            @RequestPart("settings") AiQuizSettings settings
    ) {
        try {
            // 1. Lấy số lượng câu hỏi mong muốn
            int numQuestions = settings.getNumQuestions() != null ? settings.getNumQuestions() : 10;
            if (numQuestions < 1) numQuestions = 1;
            if (numQuestions > 100) numQuestions = 100; // Hard limit

            // 2. Parse file & chia chunk văn bản (nếu file quá dài)
            String text = fileParseService.parseToPlainText(file);
            List<String> textChunks = TextChunker.splitBySize(text, 12000);
            if (textChunks.isEmpty()) textChunks = List.of(text);

            String effectivePrompt = buildPromptFromSettings(settings);
            List<JsonNode> allQuestions = new ArrayList<>();
            String quizTitle = (settings.getQuizTitle() != null && !settings.getQuizTitle().isBlank())
                    ? settings.getQuizTitle() : "Generated Quiz";

            // 3. 🔥 LẬP KẾ HOẠCH BATCHING (Thay đổi quan trọng nhất)
            // Thay vì loop qua textChunks, ta loop qua danh sách các việc cần làm (batches)
            List<BatchRequest> batches = planBatches(textChunks, numQuestions);

            System.out.println("🚀 Bắt đầu tạo " + numQuestions + " câu hỏi qua " + batches.size() + " lần gọi API.");

            for (int i = 0; i < batches.size(); i++) {
                BatchRequest batch = batches.get(i);
                try {
                    // Nếu không phải batch đầu tiên, nghỉ 5s để hồi mana cho Google
                    // LOGIC MỚI: Chỉ ngủ khi i > 0 (tức là từ lần gọi thứ 2 trở đi)
                    if (i > 0) {
                        System.out.println("zzZ Đang nghỉ 5 giây để tránh Rate Limit...");
                        Thread.sleep(5000); 
                    }

                    String json = quizGenService.generateQuizJson(
                            batch.textChunk,
                            effectivePrompt,
                            batch.askCount,
                            settings
                    );

                    // LOGIC MỚI: Nếu AI trả về rỗng (do lỗi quá tải), bỏ qua batch này để không crash
                    if (json == null || json.trim().equals("{}")) {
                        System.err.println("⚠️ Batch " + i + " thất bại do AI không trả lời. Bỏ qua.");
                        continue; 
                    }

                    JsonNode root = om.readTree(json);
                    
                    // (Logic lấy title và questions giữ nguyên)
                    if (root.hasNonNull("quizTitle")) {
                        String aiTitle = root.get("quizTitle").asText();
                        if (!aiTitle.equalsIgnoreCase("Generated Quiz")) {
                            quizTitle = aiTitle;
                        }
                    }
                    
                    if (root.has("questions") && root.get("questions").isArray()) {
                        for (JsonNode q : root.get("questions")) {
                            allQuestions.add(q);
                        }
                    }

                } catch (Exception e) {
                    System.err.println("❌ Lỗi tại batch " + i + ": " + e.getMessage());
                }
            }
            
            // Nếu sau tất cả nỗ lực mà danh sách vẫn rỗng -> Throw lỗi để Frontend biết
            if (allQuestions.isEmpty()) {
                return ResponseEntity.status(503).body(Map.of("error", "AI đang quá tải (Rate Limit). Vui lòng đợi 2 phút rồi thử lại."));
            }
            // 4. Cắt gọt nếu dư thừa
            if (allQuestions.size() > numQuestions) {
                allQuestions = allQuestions.subList(0, numQuestions);
            }

            Map<String, Object> result = Map.of(
                    "quizTitle", quizTitle,
                    "questions", allQuestions
            );
            return ResponseEntity.ok(result);

        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    // --- CÁC HÀM HỖ TRỢ MỚI ---

    // Class lưu thông tin 1 lần gọi
    private static class BatchRequest {
        String textChunk;
        int askCount;

        public BatchRequest(String textChunk, int askCount) {
            this.textChunk = textChunk;
            this.askCount = askCount;
        }
    }

    // Hàm tính toán chia nhỏ công việc
    private List<BatchRequest> planBatches(List<String> textChunks, int totalWanted) {
        List<BatchRequest> batches = new ArrayList<>();
        int chunkCount = textChunks.size();

        // Chia đều tổng số câu hỏi cho các đoạn văn bản
        int basePerTextChunk = totalWanted / chunkCount;
        int remainder = totalWanted % chunkCount;

        for (int i = 0; i < chunkCount; i++) {
            // Số câu hỏi đoạn văn bản này PHẢI tạo
            int questionsForThisText = basePerTextChunk + (i < remainder ? 1 : 0);
            
            if (questionsForThisText <= 0) continue;

            String text = textChunks.get(i);
            int remainingForThisText = questionsForThisText;

            // Chia nhỏ tiếp thành các lần gọi <= 10 câu
            while (remainingForThisText > 0) {
                int ask = Math.min(remainingForThisText, MAX_QUESTIONS_PER_BATCH);
                batches.add(new BatchRequest(text, ask));
                remainingForThisText -= ask;
            }
        }
        return batches;
    }

    private String buildPromptFromSettings(AiQuizSettings s) {
        String lang = (s.getLanguage() == null || s.getLanguage().equalsIgnoreCase("Auto"))
                ? "vi" : s.getLanguage(); 

        String diff = (s.getDifficulty() == null) ? "Medium" : s.getDifficulty();
        String type = (s.getQuestionType() == null) ? "Multiple Choice" : s.getQuestionType();
        String study = (s.getStudyMode() == null) ? "Quiz" : s.getStudyMode();
        String extra = (s.getUserPrompt() == null) ? "" : s.getUserPrompt();

        return """
        Ngôn ngữ đầu ra: %s.
        Loại câu hỏi: %s. Mục tiêu sử dụng: %s.
        Độ khó mục tiêu: %s (nếu 'Mixed' thì phân bổ hợp lý easy/medium/hard).
        Yêu cầu tuỳ chỉnh: %s
        """.formatted(lang, type, study, diff, extra).trim();
    }
}