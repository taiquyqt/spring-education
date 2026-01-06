package com.example.springboot_education.services.quiz;

import com.example.springboot_education.dtos.quiz.AiQuizSettings;
import com.google.genai.Client;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import java.util.List;
import java.util.Map;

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

        // --- (Giữ nguyên phần cấu hình Schema & System Instruction như cũ) ---
        String systemInstruction =
                "Bạn là một chuyên gia soạn đề thi trắc nghiệm chính xác và kỷ luật."
                        + " NHIỆM VỤ: Tạo danh sách câu hỏi trắc nghiệm dựa trên văn bản được cung cấp."
                        + " YÊU CẦU TUYỆT ĐỐI: "
                        + " 1. Phải tạo CHÍNH XÁC số lượng câu hỏi được yêu cầu (không được thiếu dù chỉ 1 câu)."
                        + " 2. Mỗi câu có 4 phương án (A, B, C, D) và 1 đáp án đúng."
                        + " 3. Trả về định dạng JSON chuẩn.";

        Schema optionSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "id", Schema.builder().type(Type.Known.INTEGER).build(),
                        "optionLabel", Schema.builder().type(Type.Known.STRING).enum_(List.of("A","B","C","D")).build(),
                        "optionText", Schema.builder().type(Type.Known.STRING).build()
                ))
                .required(List.of("optionLabel","optionText"))
                .build();

        Schema questionSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "questionText", Schema.builder().type(Type.Known.STRING).build(),
                        "options", Schema.builder().type(Type.Known.ARRAY).items(optionSchema).build(),
                        "correctIndex", Schema.builder().type(Type.Known.INTEGER).build(),
                        "explanation", Schema.builder().type(Type.Known.STRING).build(),
                        "topic", Schema.builder().type(Type.Known.STRING).build(),
                        "difficulty", Schema.builder().type(Type.Known.STRING).enum_(List.of("easy","medium","hard")).build(),
                        "questionType", Schema.builder().type(Type.Known.STRING).enum_(List.of("ONE_CHOICE","MULTI_CHOICE","TRUE_FALSE","FILL_BLANK")).build()
                ))
                .required(List.of("questionText","options","correctIndex","questionType"))
                .build();

        Schema quizSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of(
                        "quizTitle", Schema.builder().type(Type.Known.STRING).build(),
                        "questions", Schema.builder().type(Type.Known.ARRAY).items(questionSchema).build()
                ))
                .required(List.of("quizTitle","questions"))
                .build();

        float temperature = 0.2f;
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

        // 🔥 PHẦN SỬA ĐỔI QUAN TRỌNG NHẤT: SMART RETRY LOGIC 🔥
        int maxRetries = 3; // Tăng số lần thử lại lên 3
        int attempt = 0;

        while (attempt <= maxRetries) {
            try {
                System.out.println("🤖 Đang gọi AI (Lần thử " + (attempt + 1) + ")...");
                GenerateContentResponse resp = client.models.generateContent(model, prompt, config);
                return resp.text();

            } catch (Exception e) {
                String errorMsg = e.getMessage();
                System.err.println("⚠️ Lỗi gọi AI: " + errorMsg);

                // Kiểm tra xem có phải lỗi 429 (Quota) không
                if (errorMsg != null && errorMsg.contains("429")) {
                    attempt++;
                    
                    // Chiến thuật Backoff: Đợi càng lúc càng lâu
                    // Lần 1: 20s, Lần 2: 40s, Lần 3: 60s...
                    long waitTime = 20000L * attempt; 
                    
                    if (attempt > maxRetries) {
                        System.err.println("❌ Đã thử quá số lần cho phép. Bỏ cuộc.");
                        throw new RuntimeException("AI quá tải, vui lòng thử lại sau vài phút.");
                    }

                    System.out.println("⏳ Hết quota (429). Hệ thống sẽ đợi " + (waitTime/1000) + " giây rồi thử lại...");
                    try {
                        Thread.sleep(waitTime); 
                    } catch (InterruptedException ignored) {}
                } else {
                    // Nếu lỗi khác (không phải 429) thì throw luôn, không retry
                    throw e; 
                }
            }
        }
        return "{}";
    }
}