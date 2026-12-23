///
/// Память в файле: то, что агент узнал, переживает перезапуск.
///


import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.time.Duration;
import java.util.Map;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen4:35b-a3b-q4_K_M";
//static final String MODEL = "qwen3:30b";

// Модель на сервере не живёт в памяти постоянно: после простоя она выгружается,
// и первый запрос ждёт загрузки с диска — минуты. Значение по умолчанию (60 секунд)
// такую паузу не переживёт: будет «request timed out» ещё до ответа модели.
static final Duration TIMEOUT = Duration.ofMinutes(5);
static final ObjectMapper JSON = new ObjectMapper();

/// Служебный агент вынимает из реплики устойчивые предпочтения — то, что
/// пригодится и через три месяца. Разовые просьбы сюда попадать не должны.
interface FactExtractor {

    @SystemMessage("""
            Вы извлекаете из реплики студента УСТОЙЧИВЫЕ предпочтения:
            как ему удобно учиться, когда он занимается, имя и номер студенческого билета,
            предпочтения по изучению.
            Каждый факт — короткой фразой. Разовые просьбы про конкретный
            модуль не берите. Если устойчивых фактов нет — верните пустой список.
            """)
    FactsArchive.Facts extract(String line);
}

/// Объект, заведующий хранением файла фактов о студенте.
static class FactsArchive {
    record Facts(List<String> facts) {}

    static Path memoryFile(String studentID) {
        return Path.of("facts-" + studentID + ".json");
    }

    static List<String> load(String studentID) {
        if (!filled(studentID)) {
            return new ArrayList<>();
        }
        try {
            return Files.exists(memoryFile(studentID))
                    ? new ArrayList<>(List.of(JSON.readValue(memoryFile(studentID).toFile(), String[].class)))
                    : new ArrayList<>();
        } catch (IOException failure) {
            return new ArrayList<>();
        }
    }

    static void save(String studentID, List<String> facts) {
        if (!filled(studentID)) {
            IO.println("  [память] не указан Student ID ");
            return;
        }
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(memoryFile(studentID).toFile(), facts);
        } catch (IOException failure) {
            IO.println("  [память] не удалось сохранить: " + failure.getMessage());
        }
    }
}

/// Объект, ответственный за хранение файла сообщений студента.
/// Весь архив сообщений — два метода. Третий нужен, чтобы уметь забывать.
static class FileArchive implements ChatMemoryStore {

    static Path fileFor(Object dialogId) {
        return Path.of("dialog-" + dialogId + ".json");
    }

    // ⚠️ Библиотека читает хранилище по нескольку раз за один ход, поэтому
    // печатать что-либо отсюда — значит залить экран.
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

    static int archived(Object dialogId) {
        return new FileArchive().getMessages(dialogId).size();
    }
}

static String instructionsFor(List<String> facts) {
    String known = facts.isEmpty()
            ? "Про студента пока ничего не известно."
            : "Известно про студента:\n- " + String.join("\n- ", facts);

    return """
            Вы куратор онлайн-школы. Составляя план занятий, всегда учитывайте
            известные предпочтения студента. Отвечаете кратко и только по-русски.
            Никаких иероглифов в ответе быть не должно.
            Пока не известен номер студенческого билета, ответов по существу запроса не даёте.
            Если известно имя, обращайся по имени.
            """ + known;
}

/// Запросы будут разделены по dialogId
interface Tutor {
    String ask(@MemoryId String dialogId, @UserMessage String question);
}

static void sendRequest(ChatModel model, String personId, String question) {
    Tutor tutor = AiServices.builder(Tutor.class)
            .chatModel(model)
            // memoryId определяется набором фактов о студенте из файла,
            // т.е. диалоги разделены по студентам
            .systemMessageProvider(memoryId -> instructionsFor(FactsArchive.load(personId)))
            // dialogId будет разным для разных студентов (наборов фактов)
            .chatMemoryProvider(dialogId -> MessageWindowChatMemory.builder()
                    .id(dialogId)
                    .maxMessages(20)
                    .chatMemoryStore(new FileArchive())
                    .build())
            .build();

    IO.println("\n[архив] в начале хода сообщений: " + FileArchive.archived(personId) + "\n");
    IO.println("Студент " + personId + " : " + question);
    IO.println("Куратор: " + tutor.ask(personId, question));
    IO.println("\n[архив] после хода сообщений: " + FileArchive.archived(personId) + "\n");
}

void main() throws IOException {

    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .build();

    ChatModel strict = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .responseFormat(ResponseFormat.JSON)
            .build();

    FactExtractor extractor = AiServices.create(FactExtractor.class, strict);

    IO.println(">>> Сентябрь: куратор впервые слышит про предпочтения\n");

    String s1 = """
            Дай план по модулю M-02. На будущее: мой студенческий S-4455, имя - Василий Буров,
            я всегда прошу текстовые конспекты вместо видео, занимаюсь по вечерам, не курю,
            люблю программировать на java.
            """;
    // создаём список фактов на основании первого сообщения студента
    List<String> facts = new ArrayList<>(extractor.extract(s1).facts());
    facts = deleteDuplicatesNormalized(facts); // убираем дубли (без учёта регистра сообщений)
    String studentId = extractStudentId(facts); // извлекаем номер студенческого билета

    // Урок начинается с чистого листа, чтобы прогон был воспроизводимым.
    if (filled(studentId)) {
        Files.deleteIfExists(FactsArchive.memoryFile(studentId)); // чистим файл с фактами
        FileArchive archive = new FileArchive();
        archive.deleteMessages(studentId);
    }

    IO.println("  идентифицирован студенческий билет: " + studentId + "\n");

    sendRequest(model, studentId, s1);

    FactsArchive.save(studentId, facts); // сохраняем факты по номеру студенческого билета
    IO.println("  [память] записано фактов: " + facts.size() + "\n");

    IO.println(">>> Декабрь: новый агент, новая история — а память на месте\n");

    String s2 = "Привет, мой студенческий S-4455. О чём мы ранее говорили?";
    studentId = extractStudentId(s2);

    sendRequest(model, studentId, s2);

    IO.println("[диагностика] содержимое " + FactsArchive.memoryFile(studentId) + ":");
    FactsArchive.load(studentId).forEach(fact -> IO.println("  - " + fact));

    String s3 = "Составь план по модулю M-05 на следующую неделю.";
    sendRequest(model, studentId, s3);

    String s4 = "Я уже знаю ООП в Python, что ещё надо сделать по модулю M-05?";
    sendRequest(model, studentId, s4);

    String s5 = "Удали мой архив сообщений";
    sendRequest(model, studentId, s5);

}

///
/// Далее идут служебные программы - утилиты
///

// проверка строки на наличие в ней значения
static boolean filled(String value) {
    return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.strip());
}

// выделение номера студента из строки
static String extractStudentId(String input) {
    if (input == null || input.isEmpty()) {
        return "";
    }
    // Ищем S, за которым идут ровно 4 цифры.
    // \b — граница слова, чтобы не захватить S12345 и т.п.
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\bS-\\d{4}\\b");
    java.util.regex.Matcher matcher = pattern.matcher(input);

    if (matcher.find()) {
        return matcher.group();
    } else {
        return "";
    }
}

// выделение номера студента из списка строк (берется первый номер в списке)
String extractStudentId(List<String> facts){
    return facts.stream()
            .map(fact -> extractStudentId(fact))
            .filter(code -> !code.isEmpty())
            .findFirst()
            .orElse("");
}

// удаление дубликатов строк из списка без учёта регистра
static List<String> deleteDuplicatesNormalized(List<String> list) {
    if (list == null) {
        return null;
    }
    Map<String, String> normalizedToOriginal = new LinkedHashMap<>();
    for (String str : list) {
        if (str == null) continue;
        String key = str.trim().toLowerCase();
        // оставляем первое вхождение как оригинал
        normalizedToOriginal.putIfAbsent(key, str);
    }
    return new ArrayList<>(normalizedToOriginal.values());
}
