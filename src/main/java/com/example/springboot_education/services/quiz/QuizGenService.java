package com.example.springboot_education.services.quiz;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.example.springboot_education.dtos.quiz.AiQuizSettings;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;

@Service
public class QuizGenService {

    private final Client client;

    @Value("${GEMINI_MODEL:gemini-2.5-flash}")
    private String model;

    public QuizGenService(Client client) {
        this.client = client;
    }

    public String generateQuizJson(String extractedText,
            String effectivePrompt,
            int numQuestions,
            AiQuizSettings settings) {

        // --- (Cấu hình Schema & System Instruction) ---
        String systemInstruction = "Bạn là một chuyên gia soạn đề thi trắc nghiệm chính xác và kỷ luật."
                + " NHIỆM VỤ: Tạo danh sách câu hỏi trắc nghiệm dựa trên văn bản được cung cấp."
                + " YÊU CẦU TUYỆT ĐỐI: "
                + " 1. Phải tạo CHÍNH XÁC số lượng câu hỏi được yêu cầu (không được thiếu dù chỉ 1 câu)."
                + " 2. Mỗi câu có 4 phương án (A, B, C, D) và 1 đáp án đúng."
                + " 3. Trả về định dạng JSON chuẩn.";
                //cấu trúc đáp án
        Schema optionSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "id", Schema.builder().type(Type.Known.INTEGER).build(),
                        "optionLabel",
                        Schema.builder().type(Type.Known.STRING).enum_(List.of("A", "B", "C", "D")).build(),
                        "optionText", Schema.builder().type(Type.Known.STRING).build()))
                .required(List.of("optionLabel", "optionText"))
                .build();
                    //cấu trúc câu hỏi
        Schema questionSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "questionText", Schema.builder().type(Type.Known.STRING).build(),
                        "options", Schema.builder().type(Type.Known.ARRAY).items(optionSchema).build(),
                        "correctIndex", Schema.builder().type(Type.Known.INTEGER).build(),
                        "explanation", Schema.builder().type(Type.Known.STRING).build(),
                        "topic", Schema.builder().type(Type.Known.STRING).build(),
                        "difficulty",
                        Schema.builder().type(Type.Known.STRING).enum_(List.of("easy", "medium", "hard")).build(),
                        "questionType",
                        Schema.builder().type(Type.Known.STRING)
                                .enum_(List.of("ONE_CHOICE", "MULTI_CHOICE", "TRUE_FALSE", "FILL_BLANK")).build()))
                .required(List.of("questionText", "options", "correctIndex", "questionType"))
                .build();
                    //cấu trúc toàn bộ bài quiz
        Schema quizSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "quizTitle", Schema.builder().type(Type.Known.STRING).build(),
                        "questions", Schema.builder().type(Type.Known.ARRAY).items(questionSchema).build()))
                .required(List.of("quizTitle", "questions"))
                .build();
        // --- (Cấu hình gọi AI) ---
        float temperature = 0.2f; // câu trả lời chính xác, ít sáng tạo
        if (settings != null && "creative".equalsIgnoreCase(settings.getAiLevel())) {
            temperature = 0.5f;
        }

        GenerateContentConfig config = GenerateContentConfig.builder()
                .systemInstruction(Content.builder()
                        .role("system")
                        .parts(List.of(Part.builder().text(systemInstruction).build()))
                        .build())
                .responseMimeType("application/json")
                .responseSchema(quizSchema)
                .temperature(temperature)
                .topK(40f)
                .topP(0.95f)
                .maxOutputTokens(8192)
                .build();

        String prompt = """
                [YÊU CẦU QUAN TRỌNG]
                Hãy tạo chính xác %d câu hỏi trắc nghiệm (Bắt buộc phải đủ %d câu).
                Nếu tài liệu không đủ dài, hãy chia nhỏ ý để đạt đủ số lượng.

                [CHỦ ĐỀ/YÊU CẦU]
                %s

                [NỘI DUNG TÀI LIỆU]
                %s
                """.formatted(numQuestions, numQuestions, effectivePrompt, extractedText);
        // --- (Xử lý gọi AI với cơ chế retry khi gặp lỗi 429) ---
        int maxRetries = 2; 
        int attempt = 0;

        while (attempt <= maxRetries) {
            try {
                System.out.println("🤖 Đang gọi AI (Lần thử " + (attempt + 1) + ")...");
                GenerateContentResponse resp = client.models.generateContent(model, prompt, config);
                return resp.text();

            } catch (Exception e) {
                String errorMsg = e.getMessage();
                if (errorMsg != null && errorMsg.contains("429")) {
                    attempt++;

                    if (attempt > maxRetries) {
                        throw new RuntimeException("AI đạt giới hạn 5 lượt gọi/phút. Vui lòng thử lại sau.");
                    }

                    // Tại sao 62s? Vì giới hạn RPM tính theo cửa sổ 60 giây.
                    // Đợi 62s đảm bảo bạn chắc chắn bước sang một "phút mới" hoàn toàn.
                    long waitTime = 62000L;

                    System.out.println("⏳ Chạm giới hạn RPM (5 req/min). Đang nghỉ 62s để reset hạn ngạch...");
                    try {
                        Thread.sleep(waitTime);
                    } catch (InterruptedException ignored) {
                    }
                } else {
                    throw e;
                }
            }
        }

        return "{}";
    }
}