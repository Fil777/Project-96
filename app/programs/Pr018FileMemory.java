/// Память в файле: то, что агент узнал, переживает перезапуск.
///
/// Карточка прошлого урока жила в поле объекта — то есть до конца программы.
/// Здесь она уезжает в файл, и «завтра» куратор помнит предпочтения студента,
/// хотя истории разговора у него нет никакой.
///
/// Обратите внимание на разделение: история — это стенограмма, она сессионная
/// и одноразовая. Факты о человеке — это профиль, он живёт дольше диалога.

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.time.Duration;
import java.util.Map;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";

// Модель на сервере не живёт в памяти постоянно: после простоя она выгружается,
// и первый запрос ждёт загрузки с диска — минуты. Значение по умолчанию (60 секунд)
// такую паузу не переживёт: будет «request timed out» ещё до ответа модели.
static final Duration TIMEOUT = Duration.ofMinutes(5);
static final String DEFAULT_STUDENT_ID = "S-0000";

static final ObjectMapper JSON = new ObjectMapper();

static Path memoryFile(String studentID) {
    return Path.of("student-memory-" + studentID + ".json");
}

static boolean filled(String value) {
    return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.strip());
}

/// Служебный агент вынимает из реплики устойчивые предпочтения — то, что
/// пригодится и через три месяца. Разовые просьбы сюда попадать не должны.
interface FactExtractor {

    @SystemMessage("""
            Вы извлекаете из реплики студента УСТОЙЧИВЫЕ предпочтения:
            как ему удобно учиться, когда он занимается, имя и номер студенческого билета.
            Каждый факт — короткой фразой. Разовые просьбы про конкретный
            модуль не берите. Если устойчивых фактов нет — верните пустой список.""")
    Facts extract(String line);
}

record Facts(List<String> facts) {}

static List<String> load(String studentID) {
    if (!filled(studentID)){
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
    if (!filled(studentID)){
        IO.println("  [память] не указан Student ID ");
        return;
    }
    try {
        JSON.writerWithDefaultPrettyPrinter().writeValue(memoryFile(studentID).toFile(), facts);
    } catch (IOException failure) {
        IO.println("  [память] не удалось сохранить: " + failure.getMessage());
    }
}

interface Tutor {
    String ask(String question);
}

static String instructionsFor(List<String> facts) {
    String known = facts.isEmpty()
            ? "Про студента пока ничего не известно."
            : "Известно про студента:\n- " + String.join("\n- ", facts);

    return """
            Вы куратор онлайн-школы. Составляя план занятий, всегда учитывайте
            известные предпочтения студента. Отвечаете кратко и только по-русски.
            Пока не известен номер студенческого билета, ответов по существу запроса не даёте.
            Если известно имя, обращайся по имени.
            """ + known;
}

void main() throws IOException {
    // Урок начинается с чистого листа, чтобы прогон был воспроизводимым.
    Files.deleteIfExists(memoryFile(DEFAULT_STUDENT_ID));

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

    String first = """
            Дай план по модулю M-02. На будущее: мой студенческий S-4455, имя - Василий Буров,
            я всегда прошу текстовые конспекты вместо видео, занимаюсь по вечерам, не курю.""";
    IO.println("Студент: " + first);
    IO.println("Куратор: " + tutorWith(model, load(DEFAULT_STUDENT_ID)).ask(first) + "\n");

    var facts = load(DEFAULT_STUDENT_ID);
    facts.addAll(extractor.extract(first).facts()); // пополняем список фактов
    facts = deleteDuplicatesNormalized(facts); // убираем дубли (без учёта регистра сообщений)
    String studentId = extractStudentId(facts); // извлекаем номер студенческого билета
    IO.println("  идентифицирован студенческий билет: " + studentId + "\n");
    save(studentId, facts); // сохраняем факты по номеру студенческого билета
    IO.println("  [память] записано фактов: " + facts.size() + "\n");

    IO.println(">>> Декабрь: новый агент, новая история — а память на месте\n");

    String second = "Привет, мой студенческий S-4455. О чём мы ранее говорили?";
    studentId = extractStudentId(second);
    IO.println("Студент : " + second);
    IO.println("Куратор: " + tutorWith(model, load(studentId)).ask(second) + "\n");

    IO.println("[диагностика] содержимое " + memoryFile(studentId) + ":");
    load(studentId).forEach(fact -> IO.println("  - " + fact));

    String third = "Составь план по модулю M-05 на следующую неделю.";
    IO.println("\nСтудент : " + third);
    IO.println("Куратор: " + tutorWith(model, load(studentId)).ask(third) + "\n");

}

/// Каждый «день» — свежий агент без истории. Общее у них только одно:
/// файл, из которого собирается инструкция.
static Tutor tutorWith(ChatModel model, List<String> facts) {
    return AiServices.builder(Tutor.class)
            .chatModel(model)
            .systemMessageProvider(memoryId -> instructionsFor(facts))
            .build();
}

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

String extractStudentId(List<String> facts){
    return facts.stream()
            .map(fact -> extractStudentId(fact))
            .filter(code -> !code.isEmpty())
            .findFirst().map(code -> code)
            .orElse("");
}

static List<String> deleteDuplicatesNormalized(List<String> facts) {
    if (facts == null) {
        return null;
    }

    Map<String, String> normalizedToOriginal = new LinkedHashMap<>();
    for (String s : facts) {
        if (s == null) continue;
        String key = s.trim().toLowerCase();
        // оставляем первое вхождение как оригинал
        normalizedToOriginal.putIfAbsent(key, s);
    }
    return new ArrayList<>(normalizedToOriginal.values());
}
