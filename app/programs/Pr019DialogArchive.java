/// Архив диалогов: история переживает перезапуск сервиса.
///
/// Прошлый урок сохранял ФАКТЫ о студенте. Здесь сохраняется сама история —
/// стенограмма разговора целиком, чтобы после перезапуска продолжить с той же
/// реплики, а не начинать знакомство заново.
///
/// Библиотека для этого ничего специального не требует: у памяти есть шов,
/// куда подставляется своё хранилище. Наше пишет в файл, настоящее писало бы
/// в базу — разница только в двух методах.

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson;
import java.time.Duration;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";

// Модель на сервере не живёт в памяти постоянно: после простоя она выгружается,
// и первый запрос ждёт загрузки с диска — минуты. Значение по умолчанию (60 секунд)
// такую паузу не переживёт: будет «request timed out» ещё до ответа модели.
static final Duration TIMEOUT = Duration.ofMinutes(5);
static final String DIALOG_ID = "S-4471";

static final String INSTRUCTIONS = """
        Вы куратор онлайн-школы. Отвечаете кратко и всегда по-русски.""";

/// Весь архив сообщений — два метода. Третий нужен, чтобы уметь забывать: право
/// на удаление своих данных у человека есть, и хранилище обязано его дать.
static class FileArchive implements ChatMemoryStore {

    static Path fileFor(Object dialogId) {
        return Path.of("dialog-" + dialogId + ".json");
    }

    // ⚠️ Библиотека читает хранилище по нескольку раз за один ход, поэтому
    // печатать что-либо отсюда — значит залить экран. Диагностика ниже, в ask().
    @Override
    public List<ChatMessage> getMessages(Object dialogId) {
        try {
            Path file = fileFor(dialogId);
            return Files.exists(file) ? messagesFromJson(Files.readString(file)) : List.of();
        } catch (IOException failure) {
            return List.of();
        }
    }

    @Override
    public void updateMessages(Object dialogId, List<ChatMessage> messages) {
        try {
            Files.writeString(fileFor(dialogId), messagesToJson(messages));
        } catch (IOException failure) {
            IO.println("  [архив] не удалось сохранить: " + failure.getMessage());
        }
    }

    @Override
    public void deleteMessages(Object dialogId) {
        try {
            Files.deleteIfExists(fileFor(dialogId));
        } catch (IOException failure) {
            IO.println("  [архив] не удалось удалить: " + failure.getMessage());
        }
    }
}

interface Tutor {
    String ask(@MemoryId String dialogId, @UserMessage String question);
}

/// Собирает агента с нуля — как будто сервис только что запустился.
/// Общее у всех запусков одно: файлы архива на диске.
static Tutor freshTutor(ChatModel model) {
    return AiServices.builder(Tutor.class)
            .chatModel(model)
            .systemMessageProvider(memoryId -> INSTRUCTIONS)
            .chatMemoryProvider(dialogId -> MessageWindowChatMemory.builder()
                    .id(dialogId)
                    .maxMessages(20)
                    .chatMemoryStore(new FileArchive())
                    .build())
            .build();
}

void main() throws IOException {
    Files.deleteIfExists(FileArchive.fileFor(DIALOG_ID));

    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .build();

    IO.println(">>> Запуск сервиса №1\n");
    Tutor first = freshTutor(model);
    ask(first, "Меня зовут Сергей, я застрял на задании модуля M-03.");

    IO.println(">>> Сервис перезапустили: объекты новые, диск тот же\n");
    Tutor second = freshTutor(model);
    ask(second, "Напомни, как меня зовут и на каком я модуле?");

    IO.println("[диагностика] размер архива: "
            + Files.size(FileArchive.fileFor(DIALOG_ID)) + " байт");
}

static void ask(Tutor tutor, String question) {
    IO.println("  [архив] в начале хода сообщений: " + archived());
    IO.println("Студент: " + question);
    IO.println("Куратор: " + tutor.ask(DIALOG_ID, question));
    IO.println("  [архив] после хода сообщений: " + archived() + "\n");
}

static int archived() {
    return new FileArchive().getMessages(DIALOG_ID).size();
}