package com.example.springboot_education.controllers.quiz;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.example.springboot_education.dtos.quiz.AiQuizSettings;
import com.example.springboot_education.services.quiz.FileParseService;//Thư viện đọc file
import com.example.springboot_education.services.quiz.QuizGenService;
import com.example.springboot_education.untils.TextChunker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/ai/quiz")
public class QuizGenController {

    private final FileParseService fileParseService;
    private final QuizGenService quizGenService;
    private final ObjectMapper om = new ObjectMapper();

    // Giới hạn 10 câu mỗi lần gọi để AI hoạt động chính xác nhất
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
            // 1. Cấu hình số lượng câu hỏi
            int numQuestions = settings.getNumQuestions() != null ? settings.getNumQuestions() : 10;
            if (numQuestions < 1) numQuestions = 1;
            if (numQuestions > 100) numQuestions = 100;

            // 2. Xử lý văn bản từ file [cite: 5, 80]
            String text = fileParseService.parseToPlainText(file);
            List<String> textChunks = TextChunker.splitBySize(text, 12000);
            if (textChunks.isEmpty()) textChunks = List.of(text);

            String effectivePrompt = buildPromptFromSettings(settings);
            List<JsonNode> allQuestions = new ArrayList<>();
            String quizTitle = (settings.getQuizTitle() != null && !settings.getQuizTitle().isBlank())
                    ? settings.getQuizTitle() : "Generated Quiz";

            // 3. Lập kế hoạch chia nhỏ các đợt gọi (Batches)
            List<BatchRequest> batches = planBatches(textChunks, numQuestions);
            System.out.println("🚀 Tổng kế hoạch: " + batches.size() + " batches cho " + numQuestions + " câu hỏi.");

            // 4. Vòng lặp thực thi tuần tự (Sequential Processing)
            for (int i = 0; i < batches.size(); i++) {
                BatchRequest batch = batches.get(i);
                boolean success = false;
                int retryCount = 0;

                while (!success && retryCount < 2) {
                    try {
                        // CHIẾN THUẬT NÉ LỖI 429: 
                        // Nghỉ ít nhất 13s giữa các request thành công.
                        // Nếu bị lỗi và phải retry, nghỉ hẳn 62s để reset Quota.
                        if (i > 0 || retryCount > 0) {
                            long sleepTime = (retryCount > 0) ? 62000L : 13000L;  // Giới hạn RPM là 5 req/phút, tức là 1 req/12s. Nghỉ 13s để an toàn.
                            System.out.println("zzZ Đang nghỉ " + (sleepTime / 1000) + "s để bảo vệ RPM...");
                            Thread.sleep(sleepTime);
                        }

                        String json = quizGenService.generateQuizJson(
                                batch.textChunk,
                                effectivePrompt,
                                batch.askCount,
                                settings
                        );

                        if (json != null && !json.trim().equals("{}")) {
                            JsonNode root = om.readTree(json);
                            
                            // Cập nhật Title nếu AI gợi ý hay hơn
                            if (root.hasNonNull("quizTitle")) {
                                String aiTitle = root.get("quizTitle").asText();
                                if (!aiTitle.equalsIgnoreCase("Generated Quiz")) {
                                    quizTitle = aiTitle;
                                }
                            }

                            // Gom câu hỏi từ batch này vào danh sách tổng
                            if (root.has("questions") && root.get("questions").isArray()) {
                                for (JsonNode q : root.get("questions")) {
                                    allQuestions.add(q);
                                }
                                success = true; 
                                System.out.println("✅ Batch " + (i + 1) + " thành công.");
                            }
                        }
                    } catch (Exception e) {
                        retryCount++;
                        System.err.println("⚠️ Lỗi Batch " + (i + 1) + " (Lần thử " + retryCount + "): " + e.getMessage());
                    }
                }
            }

            // Kiểm tra nếu không có câu hỏi nào được tạo
            if (allQuestions.isEmpty()) {
                return ResponseEntity.status(503).body(Map.of("error", "AI đang bận, vui lòng thử lại sau 1 phút."));
            }

            // Cắt bớt nếu dư (do AI đôi khi tạo dư câu hỏi)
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
            return ResponseEntity.status(500).body(Map.of("error", "Lỗi hệ thống: " + e.getMessage()));
        }
    }

    // --- CÁC HÀM HỖ TRỢ (Giữ nguyên logic của bạn) ---

    private List<BatchRequest> planBatches(List<String> textChunks, int totalWanted) {
        List<BatchRequest> batches = new ArrayList<>();
        int chunkCount = textChunks.size();
        int basePerTextChunk = totalWanted / chunkCount;
        int remainder = totalWanted % chunkCount;

        for (int i = 0; i < chunkCount; i++) {
            int questionsForThisText = basePerTextChunk + (i < remainder ? 1 : 0);
            if (questionsForThisText <= 0) continue;

            String text = textChunks.get(i);
            int remainingForThisText = questionsForThisText;

            while (remainingForThisText > 0) {
                int ask = Math.min(remainingForThisText, MAX_QUESTIONS_PER_BATCH);
                batches.add(new BatchRequest(text, ask));
                remainingForThisText -= ask;
            }
        }
        return batches;
    }

    private String buildPromptFromSettings(AiQuizSettings s) {
        String lang = (s.getLanguage() == null || s.getLanguage().equalsIgnoreCase("Auto")) ? "vi" : s.getLanguage(); 
        String diff = (s.getDifficulty() == null) ? "Medium" : s.getDifficulty();
        String type = (s.getQuestionType() == null) ? "Multiple Choice" : s.getQuestionType();
        return """
        Ngôn ngữ: %s. Loại: %s. Độ khó: %s.
        Yêu cầu bổ sung: %s
        """.formatted(lang, type, diff, s.getUserPrompt() != null ? s.getUserPrompt() : "").trim();
    }

    private static class BatchRequest {
        String textChunk;
        int askCount;
        public BatchRequest(String textChunk, int askCount) {
            this.textChunk = textChunk;
            this.askCount = askCount;
        }
    }
}