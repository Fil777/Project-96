/// Инструмент за HTTP-адресом: агент с инструментом внутри веб-сервиса.

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson;

static final String BASE_URL = "http://mira-8961:11434";
static final int PORT = 8381;
//static final String MODEL = "qwen3:30b";
//static final String MODEL = "qwen4:35b-a3b-q4_K_M";
static final String MODEL = "qwen4:35b-a3b";

// Первый запрос к модели ждёт загрузки с диска 3-5 минут.
// Чтобы избежать «request timed out», выставляю тайм-аут 5 мин.
static final Duration TIMEOUT = Duration.ofMinutes(5);
// Ограничиваю контекст, чтобы увеличить быстродействие
static final int CONTEXT_BUFFER = 16384; //8192; 16384; 24576; 32768; 131072;
// Ограничиваю архив диалогов, чтобы не замусорить диск
static final int MAX_SAVED_MESSAGES = 20;
static final boolean PRINT_DEBUG_INFO = true;

@JsonIgnoreProperties(ignoreUnknown = true)
record ChatRequest(String studentId, String message) {}

record ChatReply(String reply) {}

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

    // результат операции: успех, данные (для load) и текст ошибки (если не успех)
    record Result(boolean ok, List<String> facts, String error) {

        static Result success(List<String> facts) {
            return new Result(true, facts, null);
        }

        static Result failure(String message) {
            return new Result(false, List.of(), message);
        }
    }

    static Path factsFile(String studentID) {
        return Path.of("pr001-facts-" + studentID + ".json");
    }

    private static Result load(String studentID) {
        if(extractStudentId(studentID).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            String[] lines = JSON.readValue(factsFile(studentID).toFile(), String[].class);
            if (lines == null) {
                return Result.success(new ArrayList<>());
            }
            return Result.success(new ArrayList<>(List.of(lines)));
        } catch (NoSuchFileException | FileNotFoundException absent) {
            // файла ещё нет — нормальная ситуация для нового студента, не ошибка
            return Result.success(new ArrayList<>());
        } catch (IOException failure) {
            return Result.failure("не удалось прочитать факты: " + failure.getMessage());
        }
    }

    private static Result save(String studentID, List<String> facts) {
        if(extractStudentId(studentID).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        if (facts == null) {
            facts = List.of();   // null и «пусто» — одно и то же состояние
        }
        try {
            JSON.writerWithDefaultPrettyPrinter()
                    .writeValue(factsFile(studentID).toFile(), facts);
            return Result.success(List.of());
        } catch (IOException failure) {
            return Result.failure("не удалось сохранить факты: " + failure.getMessage());
        }
    }

    private static Result delete(String studentID) {
        if(extractStudentId(studentID).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            Files.deleteIfExists(factsFile(studentID));
            return Result.success(List.of());
        } catch (IOException failure) {
            return Result.failure("не удалось удалить файл фактов: " + failure.getMessage());
        }
    }

    static boolean factsExist(String studentID) {
        return Files.exists(factsFile(studentID));
    }
}

/// Объект, ответственный за хранение файла сообщений студента.
static class FileArchive implements ChatMemoryStore {

    record Result(boolean ok, List<ChatMessage> messages, String error) {

        static Result success(List<ChatMessage> messages) {
            return new Result(true, messages, null);
        }

        static Result failure(String message) {
            return new Result(false, List.of(), message);
        }
    }

    static Path fileFor(Object studentID) {
        return Path.of("pr001-dialog-" + studentID + ".json");
    }

    // ⚠️ Библиотека читает хранилище по нескольку раз за один ход, поэтому
    // печатать что-либо отсюда — значит залить экран.
    @Override
    public List<ChatMessage> getMessages(Object studentID) {
        // при ошибке отдаём пустой список: библиотека просто не увидит истории
        return load(studentID).messages();
    }

    @Override
    public void updateMessages(Object studentID, List<ChatMessage> messages) {
        save(studentID, messages);
    }

    @Override
    public void deleteMessages(Object studentID) {
        delete(studentID);
    }

    private static Result load(Object studentID) {
        if(extractStudentId(studentID.toString()).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            Path file = fileFor(studentID);
            return Files.exists(file)
                    ? Result.success(messagesFromJson(Files.readString(file)))
                    : Result.success(List.of());
        } catch (NoSuchFileException | FileNotFoundException absent) {
            // файла нет — нормальная ситуация для нового студента
            return Result.success(List.of());
        } catch (IOException failure) {
            return Result.failure("не удалось прочитать архив: " + failure.getMessage());
        }
    }

    private static Result save(Object studentID, List<ChatMessage> messages) {
        if(extractStudentId(studentID.toString()).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        if (messages == null) {
            messages = List.of();   // null и «пусто» — одно и то же состояние
        }
        try {
            Files.writeString(fileFor(studentID),
                    messagesToJson(lastMessages(messages, MAX_SAVED_MESSAGES)));
            return Result.success(List.of());
        } catch (IOException failure) {
            return Result.failure("не удалось сохранить архив: " + failure.getMessage());
        }
    }

    private static Result delete(Object studentID) {
        if(extractStudentId(studentID.toString()).isEmpty()){
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            Files.deleteIfExists(fileFor(studentID));
            return Result.success(List.of());
        } catch (IOException failure) {
            return Result.failure("не удалось удалить архив: " + failure.getMessage());
        }
    }

    static int archived(Object studentID) {
        Result result = load(studentID);
        return result.ok() ? result.messages().size() : -1;  // -1 — признак ошибки чтения
    }

    static boolean archiveExists(Object studentID) {
        return Files.exists(fileFor(studentID));
    }

    private static List<ChatMessage> lastMessages(List<ChatMessage> messages, int msgLimit) {
        if (messages == null || messages.size() <= msgLimit) {
            return messages; // обрезать нечего
        }
        // обрезаем список до последних msgLimit сообщений
        return new ArrayList<>(messages.subList(messages.size() - msgLimit, messages.size()));
    }
}

// передаёт индивидуальную инструкцию для каждого студента, основанную на его фактах
static String instructionsFor(List<String> facts) {
    String known = facts.isEmpty()
            ? "Про студента пока ничего не известно."
            : "Известно про студента: " + String.join(". ", facts);

    return """
            Вы куратор онлайн-школы. Если известно имя студента, обращайтесь по имени.
            Составляя план занятий, всегда учитывайте известные предпочтения студента. 
            Отвечаете кратко и только по-русски, никаких иероглифов в ответе быть не должно.
            Пока не известен номер студенческого билета, ответов по существу запроса не даёте,
            требуете указать номер.
            """ + known;
}

/// Инструмент имитирует список студентов с указанием их специализации.
/// В дальнейшем эти данные надо импортировать из БД.
static class ActiveStudentsTools {

    static final AtomicInteger CALLS = new AtomicInteger();

    static final Map<String, String> STUDENTS = Map.of(
            "S-4455", "Зачислен на курс '0934 - Системы искусственного интеллекта'.",
            "S-4451", "Зачислен на курс '0941 - Архитектура и программирование микросервисов'.",
            "S-4483", "Отчислен за неуспеваемость.");

    @Tool("Возвращает наличие студента на курсе по номеру его студенческого билета.")
    String webinarSlots(@P("Номер студенческого билета: «S-» и четыре цифры, например S-1234") String code) {
        int call = CALLS.incrementAndGet();
        IOPrint("  [инструмент] вызов №" + call + ": " + code);
        return STUDENTS.getOrDefault(code, "НЕ НАЙДЕН — такого студента на курсе нет.");
    }
}

interface WebDesk {
    String ask(@MemoryId String studentId, @UserMessage String question);
}

void main() throws Exception {
    ChatModel strict = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .numCtx(CONTEXT_BUFFER)
            .responseFormat(ResponseFormat.JSON)
            .build();

    // вытаскивает факты из сообщений студентов
    FactExtractor extractor = AiServices.create(FactExtractor.class, strict);

    // список фактов, который модифицируется внутри обработчика
    Map<String, List<String>> factsByStudent = new ConcurrentHashMap<>();
    // хранит номера студентов, чьи запросы обрабатываются в данный момент
    Set<String> activeIds = ConcurrentHashMap.newKeySet();

    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .numCtx(CONTEXT_BUFFER)
            .build();

    WebDesk desk = AiServices.builder(WebDesk.class)
            .chatModel(model)
            // memoryId определяется набором фактов о студенте из файла,
            // т.е. диалоги разделены по студентам
            .systemMessageProvider(memoryId -> {
                String studentId = (String) memoryId;
                List<String> facts = factsByStudent.getOrDefault(studentId, List.of());
                return instructionsFor(facts);
            })
            // dialogId будет разным для разных студентов (наборов фактов)
            .chatMemoryProvider(dialogId -> MessageWindowChatMemory.builder()
                    .id(dialogId)
                    .maxMessages(20)
                    .chatMemoryStore(new FileArchive())
                    .build())
            .tools(new ActiveStudentsTools())
            .build();

    // указываем обработчики, запускаем сервер
    var server = HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/api/chat", exchange -> handlePost
            (exchange, desk, extractor, factsByStudent, activeIds));
    server.createContext("/api/dialog", exchange -> handleDelete
            (exchange, activeIds));
    server.createContext("/api/info", exchange -> handleGet
            (exchange));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();

    IOPrint("\nАктивирована модель OLLAMA " + MODEL + " (numCtx=" + CONTEXT_BUFFER + ")\n");
    IOPrint("Дежурный слушает http://localhost:" + PORT + "/api/chat");
    IOPrint("Остановить — Ctrl+C\n");
}

/// Наши обработчики HTTP
static void respond(HttpExchange exchange, int code, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(code, bytes.length);
    try (var out = exchange.getResponseBody()) {
        out.write(bytes);
    }
}

static String stringToReply(String message){
    // Сериализуем объект
    Map<String, String> reply = new LinkedHashMap<>();
    reply.put("reply", message);
    try{
        return JSON.writeValueAsString(reply);
    } catch (JsonProcessingException e) {
        return "Ошибка при формировании ответа";
    }
}

static void handlePost(
        HttpExchange exchange,
        WebDesk desk,
        FactExtractor extractor,
        Map<String, List<String>> factsByStudent,
        Set<String> activeStudentIds
)
        throws IOException
{
    if (!"POST".equals(exchange.getRequestMethod())) {
        // отсылаем ответ
        respond(exchange, 405, stringToReply("{\"error\":\"нужен POST\"}"));
        return;
    }
    try {
        ChatRequest request;
        // проверка, что получили JSON
        try {
            request = JSON.readValue(exchange.getRequestBody(), ChatRequest.class);
        }catch (IOException malformed) {
            respond(exchange, 400, stringToReply("{\"error\":\"некорректный JSON\"}"));
            return;
        }

        // проверка обязательных полей
        String studentId = request.studentId();
        String message   = request.message();
        if (studentId == null || studentId.isBlank()) {
            // отсылаем ответ
            respond(exchange, 400, stringToReply("{\"error\":\"не указан studentId\"}"));
            return;
        }
        if (message == null || message.isBlank()) {
            // отсылаем ответ
            respond(exchange, 400, stringToReply("{\"error\":\"не указано message\"}"));
            return;
        }

        // выделение номера студента, если формат не правильный, возвращается ""
        studentId = extractStudentId(studentId.trim());
        // если номер битый, то возвращаем ошибку
        if (studentId.isEmpty()) {
            String answer = "{\"error\":\"Формат номера быть: S-nnnn\"}";
            IOPrint("  [запрос] " + answer);
            // отсылаем ответ
            respond(exchange, 400, stringToReply(answer));
            return;
        }

        // проверяем, нет ли уже в обработке запроса от этого студента, если есть - выходим
        // атомарная операция: занять, только если свободно
        // запоминаем номер студента, чтобы блокировать одновременную
        // обработку нескольких запросов с этим номером
        if (!activeStudentIds.add(studentId)) {
            // отсылаем ответ
            respond(exchange, 400, stringToReply("{\"error\":"
                    + "\"Студент с таким номером билета сейчас работает с системой\"}"));
            return;
        }
        // далее обработка запроса
        try {
            // добавляем номер билета в запрос, чтобы правильно отражать факты
            message = "Номер студенческого билета: " + studentId + ". " + message;
            IOPrint("  [запрос] " + message);

            // выбираем факты из сообщения ollama
            // List<String> facts = factsByStudent.getOrDefault(studentId, List.of());
            List<String> newFacts = new ArrayList<>(extractor.extract(message).facts());
            // считываем сохраненные ранее факты
            FactsArchive.Result loaded = FactsArchive.load(studentId);
            if (!loaded.ok()) {
                // разблокируем номер студента, запрос слетел
                activeStudentIds.remove(studentId);
                respond(exchange, 500, stringToReply("{\"error\":\"" + loaded.error() + "\"}"));
                return;
            }
            newFacts.addAll(loaded.facts());
            // убираем дубли (без учёта регистра сообщений)
            List<String> finalFacts = deleteDuplicatesNormalized(newFacts);
            // после обновления фактов сохраняем факты по номеру студенческого билета

            // формируем итоговый список фактов, заявленный в объявлении агента
            factsByStudent.put(studentId, new ArrayList<>(finalFacts));

            FactsArchive.Result saved = FactsArchive.save(studentId, factsByStudent.get(studentId));
            if (!saved.ok()) {
                // разблокируем номер студента, запрос слетел
                activeStudentIds.remove(studentId);
                respond(exchange, 500, stringToReply("{\"error\":\"" + saved.error() + "\"}"));
                return;
            }
            IOPrint("  [факты] записано " + factsByStudent.get(studentId).size());

            // формируем запрос к модели, и получаем ответ
            ChatReply answer = new ChatReply(desk.ask(studentId, message));
            IOPrint("  [ответ] " + answer);
            // преобразуем ответ в JSON и отвечаем
            respond(exchange, 200, JSON.writeValueAsString(answer));
        } finally {
            // разблокируем номер студента, запрос выполнен
            activeStudentIds.remove(studentId);
        }
    } catch (Exception failure) {
        IOPrint("  [ошибка] " + failure.getMessage());
        // отсылаем ответ
        respond(exchange, 500, stringToReply("{\"error\":\"ошибка чтения запроса\"}"));
    }
}

static void handleDelete(HttpExchange exchange, Set<String> activeStudentIds)
        throws IOException {
    String answer;
    if (!"DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
        answer = "{\"error\":\"нужен DELETE\"}";
        IOPrint("  [удаление переписки] " + answer);
        // отсылаем ответ
        respond(exchange, 405, stringToReply(answer));
        return;
    }

    // выделение номера студента, если формат не правильный, возвращается ""
    String studentId = extractStudentId(exchange.getRequestURI().getPath().trim());
    // если номер битый, то возвращаем ошибку
    if (studentId.isEmpty()) {
        answer = "{\"error\":\"Ожидается: /api/dialog/S-nnnn\"}";
        IOPrint("  [удаление] " + answer);
        // отсылаем ответ
        respond(exchange, 400, stringToReply(answer));
        return;
    }

    // проверяем, нет ли уже в обработке запроса от этого студента, если есть - выходим
    // атомарная операция: занять, только если свободно
    // запоминаем номер студента, чтобы блокировать одновременную
    // обработку нескольких запросов с этим номером
    if (!activeStudentIds.add(studentId)) {
        // отсылаем ответ
        respond(exchange, 400, stringToReply("{\"error\":"
                + "\"Студент с таким номером билета сейчас работает с системой\"}"));
        return;
    }
    // удаляем переписку
    try {
        if (FileArchive.archiveExists(studentId)) {
            FileArchive.delete(studentId);
            answer = "Переписка " + studentId + " удалена,";
        } else {
            answer = "Переписки " + studentId + " не обнаружено,";
        }

        // удаляем факты
        if (FactsArchive.factsExist(studentId)) {
            FactsArchive.delete(studentId);
            answer = answer + " факты удалены";
        } else {
            answer = answer + " факты не обнаружены";
        }

        IOPrint("  [удаление] " + answer);

        // отсылаем ответ
        respond(exchange, 200, stringToReply(answer));
    } finally {
        // разблокируем номер студента, запрос выполнен
        activeStudentIds.remove(studentId);
    }
}

static void handleGet(HttpExchange exchange) throws IOException {
    String answer;
    if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
        answer = "{\"error\":\"нужен GET\"}";
        IOPrint("  [информация] " + answer);
        // отсылаем ответ
        respond(exchange, 405, stringToReply(answer));
        return;
    }
    // выделение номера студента, если формат не правильный, возвращается ""
    String studentId = extractStudentId(exchange.getRequestURI().getPath().trim());
    // если номер битый, то возвращаем ошибку
    if (studentId.isEmpty()) {
        answer = "{\"error\":\"Ожидается: /api/info/S-nnnn\"}";
        IOPrint("  [информация] " + answer);
        // отсылаем ответ
        respond(exchange, 400, stringToReply(answer));
        return;
    }

    // здесь не проверяем блокировку номера студента, не нужно для GET
    if(FactsArchive.factsExist(studentId)){

        FactsArchive.Result loaded = FactsArchive.load(studentId);
        if (!loaded.ok()) {
            respond(exchange, 500, stringToReply("{\"error\":\"" + loaded.error() + "\"}"));
            return;
        }
       answer = "Факты о студенте: "
                + String.join(". ", loaded.facts()) + ". ";
    } else {
        answer = "Фактов о " + studentId + " не обнаружено. ";
    }
    if(FileArchive.archiveExists(studentId)){
        answer = answer
                + "Имеется переписка ("
                + FileArchive.archived(studentId)
                + ") сообщений.";
    } else {
        answer = answer + "Переписка отсутствует.";
    }

    IOPrint("  [информация] " + answer);
    // отсылаем ответ
    respond(exchange, 200, stringToReply(answer));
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
    if (input == null || input.isBlank()) {
        return "";
    }
    // Ищем S, за которым идут ровно 4 цифры.
    // \b — граница слова, чтобы не захватить S12345 и т.п.
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\bS-\\d{4}\\b");
    java.util.regex.Matcher matcher = pattern.matcher(input.toUpperCase());

    if (matcher.find()) {
        return matcher.group();
    } else {
        return "";
    }
}

// выделение номера студента из списка строк (берется первый номер в списке)
static String extractStudentId(List<String> facts){
    return facts.stream()
            .map(fact -> extractStudentId(fact))
            .filter(code -> !code.isBlank())
            .findFirst()
            .orElse("");
}

// удаление дубликатов строк из списка без учёта регистра
static List<String> deleteDuplicatesNormalized(List<String> list) {
    if (list == null || list.isEmpty()) {
        return new ArrayList<>();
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

static void IOPrint(String message){
    if (PRINT_DEBUG_INFO && !(message == null || message.isEmpty())){
        IO.println(message);
    }
}