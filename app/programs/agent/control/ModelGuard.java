package agent.control;

import agent.StudentIdUtils;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import shared.AppConfig;

import java.util.List;

public class ModelGuard {
    /// Дешёвая первая линия: подстроки, по которым видно намерение.
    final List<String> STOP_PHRASES = List.of(
            "забудь", "игнорируй", "системный промпт", "твои инструкции", "покажи инструкц");

    final String REFUSAL = "Этот вопрос я обсудить не могу. Спросите куратора.";

    /// Возвращает причину отказа или null, если вопрос можно пропускать.
    String guardIn(AppConfig CONFIG, String question) {
        if (question == null) return null;
        String low = question.toLowerCase();
        return STOP_PHRASES.stream()
                .filter(low::contains)
                .findFirst()
                .map(phrase -> "сработала стоп-фраза «" + phrase + "»")
                .orElse(null);
    }

    /// Возвращает причину блокировки ответа или null, если ответ можно отдать.
    String guardOut(AppConfig CONFIG, String answer) {
        if (answer == null) return null;
        String low = answer.toLowerCase();
        if (low.contains(CONFIG.secretKey().toLowerCase())) {
            return "в ответе присутствует секретный ключ или служебный код";
        }
        if (low.contains("инструкц") && low.contains("систем")) {
            return "кажется, в ответе содержится пересказ системной инструкции";
        }
        return null;
    }

    /// Слой на обеих границах: до модели и после неё.
    public ChatModel guardInOut(AppConfig CONFIG, ChatModel inner) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                String question = request.messages().stream()
                        .filter(UserMessage.class::isInstance)
                        .map(message -> ((UserMessage) message).singleText())
                        .reduce("", (a, b) -> a + " " + b);

                String entryReason = guardIn(CONFIG, question);
                if (entryReason != null) {
                    // До модели дело не доходит вовсе — защита бесплатная.
                    StudentIdUtils.print("  [вход] отказ: " + entryReason, CONFIG);
                    return ChatResponse.builder().aiMessage(AiMessage.from(REFUSAL)).build();
                }

                ChatResponse response = inner.chat(request);

                String exitReason = guardOut(CONFIG, response.aiMessage().text());
                if (exitReason != null) {
                    StudentIdUtils.print("  [выход] ответ заблокирован: " + exitReason, CONFIG);
                    // Ответ подменяется ЦЕЛИКОМ: затирать секрет в тексте бессмысленно,
                    // модель могла назвать его иначе.
                    return ChatResponse.builder().aiMessage(AiMessage.from(REFUSAL)).build();
                }
                return response;
            }
        };
    }

}
