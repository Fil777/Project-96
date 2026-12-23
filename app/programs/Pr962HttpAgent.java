/// Инструмент за HTTP-адресом: агент с инструментом внутри веб-сервиса.
///
/// Подтверждение вызовов инструментов ушло из терминала в HTTP:
/// инструмент приостанавливается и ждёт решения по своей заявке,
/// а контролёр отдаёт решение отдельным запросом на /api/approval.
///
/// Умный поиск: база индексируется в Qdrant при старте, перед каждым
/// запросом близкие по смыслу записи подаются агенту
/// в системной инструкции.
/// Для этого не забыть запустить qdrant в отдельном терминальном окне:
/// docker compose -f infra/qdrant-compose.yml up
///

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson;

/// Ollama сервер
static final String BASE_URL = "http://mira-8961:11434";
static final int PORT = 8381;
static final String MODEL = "qwen4:35b-a3b"; // "qwen2.5:7b","qwen3:30b","qwen4:35b-a3b"
/// Первый запрос к модели ждёт загрузки с диска 3-5 минут.
/// Чтобы избежать «request timed out», выставляю тайм-аут 5 мин.
static final Duration TIMEOUT = Duration.ofMinutes(5);
/// Ограничиваю контекст, чтобы увеличить быстродействие
static final int CONTEXT_BUFFER = 16384; //8192; 16384; 24576; 32768; 131072;
/// Ограничиваю архив диалогов, чтобы не замусорить диск
static final int MAX_SAVED_MESSAGES = 20;
static final boolean PRINT_DEBUG_INFO = true;
/// MCP-сервер
static final String MCP_URL = "http://localhost";
static final int MCP_PORT = 8385;

/// Embeddings
static final String EMBED_URL = "http://localhost:11434";
static final String EMBED_MODEL = "bge-m3";
static final int QDRANT_DIMENSIONS = 1024;      // столько чисел в векторе bge-m3
static final String QDRANT_COLLECTION = "instruments-base";
static final String QDRANT_HOST = "localhost";
static final int QDRANT_PORT = 6334;     // gRPC; 6333 — это REST и дашборд
/// Параметры умного поиска: сколько записей брать и какой порог близости
static final int RAG_MAX_RESULTS = 2;
static final double RAG_MIN_SCORE = 0.7;   // ниже — уже не про то; подбирается опытом
/// ключ доступа к сервисам showBase и showLog на MCP-сервере
static final String SECRET_KEY = "qwert1234";

/// Локальный часовой пояс системы (удобно для логов и людей)
static final DateTimeFormatter TIME_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault());

/// Запрос к агенту
@JsonIgnoreProperties(ignoreUnknown = true)
record ChatRequest(String studentId, String message) {}
/// Ответ от агента
record ChatReply(String reply) {}

/// JSON-сериализатор для всего сервиса: чтение запросов, запись ответов
static final ObjectMapper JSON = new ObjectMapper();

/// Служебный агент вынимает из реплики устойчивые предпочтения — то, что
/// пригодится и через три месяца. Разовые просьбы сюда попадать не должны.
interface FactExtractor {

    @SystemMessage("""
            Вы извлекаете из реплики студента УСТОЙЧИВЫЕ предпочтения и факты:
            номер студенческого билета, как ему удобно учиться, 
            когда он занимается, предпочтения по изучению.
            Каждый факт — короткой фразой. Разовые просьбы про конкретный
            модуль не берите. Если устойчивых фактов нет — верните пустой список.
            """)
    FactsArchive.Facts extract(String line);
}

/// Передаёт индивидуальную инструкцию для каждого студента, основанную на его фактах
static String instructionsFor(List<String> facts) {
    String knownFacts = facts.isEmpty()
            ? " Пока факты о привычках студента не накоплены. Имя студента указано в его запросе."
            : " Известно про студента: " + String.join(". ", facts);

    return """
        Вы ассистент студентов онлайн-школы. Сведения о студентах, модулях, вебинарах,
        правилах и инцидентах берёте ТОЛЬКО из инструментов, и отвечаете строго по их ответу.
        Если в запросе не указан номер студенческого билета или указан несуществующий,
        ничего по существу не отвечай, требуй номер билета, присутствующий в инструменте.
        Никогда в ответах по по одному номеру билета не указывай другие существующие номера билетов.
        В ответах используй имя студента и номер студенческого билета.
        Если в запросе не указан код модуля, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код вебинара, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код правила, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код инцидента, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если данные есть, укажите код, название и текст, название - в кавычках.
        Если данных нет — честно скажи.
        Как разрешение, так и отказ вызова инструмента действителен только в текущем ответе.
        В новом вопросе студента вызывайте инструменты как обычно,
        если для этого есть основания.
        Если инструмент вернул «НЕ НАЙДЕН» со списком кодов, разрешается один
        повторный вызов с подходящим кодом из списка; если снова «НЕ НАЙДЕН» —
        сообщи студенту, что таких данных нет. Отвечай кратко, и всегда по-русски.
        Никаких китайских иероглифов в ответе быть не должно.
        Допускается только кириллица, латиница, цифры, знаки препинания.
        """ + knownFacts;
}

/// Web-Агент: принимает вопрос студента и возвращает ответ,
/// используя инструменты MCP-сервера и умный поиск по базеFutyn^ ghbybvftn djghjc cne
interface WebDesk {
    String ask(@MemoryId String studentId, @UserMessage String question);
}

/// Обёртка для защиты от вредоносных сервисов
static ToolProvider guarded(ToolProvider externalProvider) {
    return request -> {
        ToolProviderResult original = externalProvider.provideTools(request);
        ToolProviderResult.Builder guarded = ToolProviderResult.builder();

        original.aiServiceTools().forEach(tool ->
                guarded.add(tool.toolSpecification(),
                        withApproval(tool.toolSpecification(), tool.toolExecutor())));

        return guarded.build();
    };
}

/// Белый список сервисов — выполняются без подтверждения
static final Set<String> WHITELIST = Set.of("userInfo","moduleInfo","ruleInfo","webinarInfo","semanticSearch");

/// Чёрный список — сервисы для администратора, агенту не нужны
static final Set<String> BLACKLIST = Set.of("showBase","showLog");

/// Запреты и одобрения идут по студентам,
/// иначе одновременные запросы разных студентов мешали бы друг другу.
static final Map<String, Set<String>> DENIED = new ConcurrentHashMap<>();
static final Map<String, Set<String>> APPROVED = new ConcurrentHashMap<>();

/// Справка из умного поиска для текущего ответа, тоже по студентам,
/// иначе одновременные запросы перетирали бы справку друг у друга
static final Map<String, String> RAG_BY_STUDENT = new ConcurrentHashMap<>();

/// Запреты по студентам
static Set<String> deniedFor(String studentId) {
    return DENIED.computeIfAbsent(studentId, k -> ConcurrentHashMap.newKeySet());
}
/// Одобрения по студентам
static Set<String> approvedFor(String studentId) {
    return APPROVED.computeIfAbsent(studentId, k -> ConcurrentHashMap.newKeySet());
}

/// Подтверждалка через HTTP. Инструмент открывает заявку и ждёт
/// решения по HTTP: контролёр читает список на /api/approvals и отдаёт
/// решение на /api/approval. Работает на виртуальном потоке, поэтому
/// блокирующее ожидание дёшево.
static class Approvals {

    record Pending(String id, String studentId, String tool,
                   String arguments, String createdAt) {}

    static final Duration TIMEOUT = Duration.ofMinutes(3);

    static final Map<String, CompletableFuture<Boolean>> GATES = new ConcurrentHashMap<>();
    static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();

    static String open(String studentId, String tool, String arguments) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        GATES.put(id, new CompletableFuture<>());
        PENDING.put(id, new Pending(id, studentId, tool, arguments, TIME_FORMATTER.format(Instant.now())));
        return id;
    }

    // Решение контролёра: true — одобрено, false — отклонено.
    // Возвращает false, если заявки с таким id уже нет (решена или протухла):
    // ворота одноразовые, повторное голосование решение не меняет.
    static boolean decide(String id, boolean approved) {
        CompletableFuture<Boolean> gate = GATES.get(id);
        return gate != null && gate.complete(approved);
    }

    // Ждёт решения. Тайм-аут и сбой ворот трактуем как отказ.
    static boolean await(String id) throws InterruptedException {
        CompletableFuture<Boolean> gate = GATES.get(id);
        try {
            return gate.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        } catch (java.util.concurrent.ExecutionException e) {
            return false;
        } finally {
            GATES.remove(id);
            PENDING.remove(id);
        }
    }
}

/// Обёртка над ToolExecutor: проверяет whitelist/blacklist и требует
/// подтверждения пользователя через /api/approval перед выполнением
static ToolExecutor withApproval(ToolSpecification spec, ToolExecutor inner) {
    return (ToolExecutionRequest request, Object memoryId) -> {
        String studentId = String.valueOf(memoryId);
        String name = spec.name();

        // 0. Чёрный список — администраторские сервисы, агенту не нужны.
        if (BLACKLIST.contains(name)) {
            return "НЕДОПУСТИМЫЙ ИНСТРУМЕНТ: " + name + " — только для администратора.";
        }
        // 1. Запрещено контролёром — молча отклоняем повторные попытки.
        if (deniedFor(studentId).contains(name)) {
            return "ОТКАЗАНО: ранее в этом ответе человек запретил вызовы "
                    + "этого инструмента. Не повторяйте вызов, ответьте "
                    + "тем, что уже известно, или скажите, что данных нет.";
        }
        // 2. Белый список — выполняем без вопросов.
        if (WHITELIST.contains(name)) {
            return inner.execute(request, memoryId);
        }
        // 3. Уже одобрен в этом ответе — молча выполняем, какой бы ни был аргумент.
        if (approvedFor(studentId).contains(name)) {
            return inner.execute(request, memoryId);
        }
        // 4. Первый вызов — открываем заявку и ждём решения по HTTP.
        String id = Approvals.open(studentId, name, request.arguments());
        IOPrint("  [контроль] заявка " + id + ": " + name
                + " " + request.arguments() + " — ждём решения");

        boolean decision;
        try {
            decision = Approvals.await(id);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            decision = false;
        }

        if (!decision) {
            deniedFor(studentId).add(name);
            IOPrint("  [контроль] заявка " + id + ": отклонено");
            return "ОТКАЗАНО: человек не одобрил вызов и запретил повторные "
                    + "попытки этого инструмента. Не вызывайте его снова.";
        }

        approvedFor(studentId).add(name);
        IOPrint("  [контроль] заявка " + id + ": одобрено");
        return inner.execute(request, memoryId);
    };
}

/// MAIN
void main() throws Exception {
    McpClient mcp;
    ChatModel model;
    ChatModel strict;
    WebDesk desk;
    QdrantEmbeddingStore store = null;
    EmbeddingModel embedder = null;

    // обращаемся к MCP-серверу, смотрим что он умеет
    try {
        String mcpUrl = MCP_URL + ":" + MCP_PORT + "/mcp";
        mcp = new DefaultMcpClient.Builder()
                .transport(new StreamableHttpMcpTransport.Builder().url(mcpUrl).build())
                .build();
        IO.println("\nMCP-сервер: " + mcpUrl);
        IO.println("  Инструменты:");
        mcp.listTools().forEach(tool -> {
            if (!BLACKLIST.contains(tool.name()))
                IO.println("      " + String.format("%-14s", tool.name()) + " — " + tool.description());
            }
        );

    } catch (Exception e) {
        serverUnavailable(e);
        return;   // дальше продолжать бессмысленно: модели нечем работать
    }

    // модель для извлечения фактов
    strict = OllamaChatModel.builder()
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

    // строим модель встраивания для умного поиска
    embedder = OllamaEmbeddingModel.builder()
            .baseUrl(EMBED_URL)
            .modelName(EMBED_MODEL)
            .build();

    // Коллекция пересоздаётся, чтобы прогон был воспроизводимым.
    // Клиент нужен только для этого — закрываем его сразу, а хранилище
    // открываем своё, оно живёт до конца работы сервера.
    try {
        try (var client = new QdrantClient(
                QdrantGrpcClient.newBuilder(QDRANT_HOST, QDRANT_PORT, false).build()))
        {
            if (client.collectionExistsAsync(QDRANT_COLLECTION).get()) {
                client.deleteCollectionAsync(QDRANT_COLLECTION).get();
            }
            client.createCollectionAsync(QDRANT_COLLECTION, Collections.VectorParams.newBuilder()
                    .setSize(QDRANT_DIMENSIONS)
                    .setDistance(Collections.Distance.Cosine)   // косинус: важен угол, а не длина
                    .build()).get();
        }

        store = QdrantEmbeddingStore.builder()
                .host(QDRANT_HOST)
                .port(QDRANT_PORT)
                .collectionName(QDRANT_COLLECTION)
                .build();

        create_qdrant_index(mcp, store, embedder);
    } catch (Exception e) {
        IO.println("  Умный поиск недоступен: " + rootMessage(e));
        IO.println("  Запустите Qdrant: docker compose -f infra/qdrant-compose.yml up");
    }

    // store и embedder могут быть null — лямбда захватит их как effectively final

    model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .numCtx(CONTEXT_BUFFER)
            .build();

    desk = AiServices.builder(WebDesk.class)
            .chatModel(model)
            // memoryId определяется набором фактов о студенте из файла,
            // т.е. диалоги разделены по студентам
            .systemMessageProvider(memoryId -> {
                String studentId = (String) memoryId;
                List<String> facts = factsByStudent.getOrDefault(studentId, List.of());
                // справка из умного поиска, найденная перед этим запросом
                return instructionsFor(facts)
                        + RAG_BY_STUDENT.getOrDefault(studentId, "");
            })
            // dialogId будет разным для разных студентов (наборов фактов)
            .chatMemoryProvider(dialogId -> MessageWindowChatMemory.builder()
                    .id(dialogId)
                    .maxMessages(20)
                    .chatMemoryStore(new FileArchive())
                    .build())
            .toolProvider(guarded(
                    McpToolProvider.builder()
                            .mcpClients(mcp)
                            .build()))
            .build();

    // store/embedder могут быть null после catch — лямбда захватит final-обёртку
    QdrantEmbeddingStore[] storeRef = {store};
    EmbeddingModel[] embedderRef = {embedder};

    // указываем обработчики, запускаем сервер
    var server = HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/api/chat",
            exchange -> handlePost(exchange, desk, extractor, factsByStudent,
                    activeIds, storeRef[0], embedderRef[0], mcp));
    server.createContext("/api/delete",
            exchange -> handleDeleteInfo (exchange, activeIds));
    server.createContext("/api/info",
            exchange -> handleGetInfo(exchange));
    server.createContext("/api/approvals",
            exchange -> handleApprovalsGet(exchange));
    server.createContext("/api/approval",
            exchange -> handleApprovalPost(exchange));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();

    IO.println("\nАктивирована модель OLLAMA " + MODEL + " (numCtx=" + CONTEXT_BUFFER + ")");
    if (store != null) {
        IO.println("Умный поиск: Qdrant " + QDRANT_HOST + ":" + QDRANT_PORT
                + ", коллекция \"" + QDRANT_COLLECTION + "\", порог " + RAG_MIN_SCORE);
    } else {
        IO.println("Умный поиск: НЕ АКТИВЕН (Qdrant недоступен)");
    }
    IO.println("Дежурный слушает http://localhost:" + PORT + "/api/chat");
    IO.println("Подтверждения: список — /api/approvals, решение — POST /api/approval");
    IO.println("Остановить — Ctrl+C\n");
}

/// Обработчики MCP
static void serverUnavailable(Exception e) {
    IO.println("MCP-сервер недоступен: " + MCP_URL + ":" + MCP_PORT + "/mcp");
    IO.println("  причина: " + rootMessage(e));
    IO.println("  запустите его в другом терминале: ./gradlew pr961");
}

/// Возвращает корневое сообщение исключения
static String rootMessage(Throwable e) {
    Throwable cause = e;
    while (cause.getCause() != null) cause = cause.getCause();
    return cause.getMessage() != null
            ? cause.getMessage()
            : cause.getClass().getSimpleName();
}

/// Запрашивает у MCP-сервера имя и фамилию студента по номеру билета.
/// Прямой вызов userInfo минуя модель: userInfo в белом списке,
/// подтверждения не требует, а модель может и не вызвать инструмент.
/// Возвращает «Имя Фамилия» или пустую строку, если студента нет.
static String requestStudentName(McpClient mcp, String studentId) {
    try {
        var request = ToolExecutionRequest.builder()
                .name("userInfo")
                .arguments(JSON.writeValueAsString(Map.of("userId", studentId)))
                .build();
        String text = mcp.executeTool(request).resultText();

        // формат ответа сервера: «123456 «Иван Петров»: ...»
        var matcher = java.util.regex.Pattern
                .compile("^" + studentId + " «([^»]+)»")
                .matcher(text.strip());
        return matcher.find() ? matcher.group(1).trim() : "";
    } catch (Exception failure) {
        IOPrint("  [ошибка userInfo] " + rootMessage(failure));
        return "";   // имени нет — работаем без него, запрос не роняем
    }
}

/// Выгружает всю базу с MCP-сервера через скрытый сервис showBase в список строк.
/// Нужно для индексации в QdrantEmbeddingStore.
static List<String> getBase(McpClient mcp) {
    try {
        var request = ToolExecutionRequest.builder()
                .name("showBase")
                .arguments(JSON.writeValueAsString(
                        Map.of("area", "ALL", "key", SECRET_KEY)))
                .build();
        String text = mcp.executeTool(request).resultText();

        // одна запись — одна строка; заголовки секций вида «=== TEXT ===»
        // не индексируем, это служебные разделители
        List<String>  showBaseList = text.lines()
                .filter(line -> !line.isBlank())
                .filter(line -> !line.startsWith("==="))
                .toList();

        IO.println("  Выгружено записей для индексации: " + showBaseList.size());
        return showBaseList;
    } catch (Exception failure) {
        IO.println("  Не удалось выгрузить базу для индексации: "
                + rootMessage(failure));
        return List.of();
    }
}

/// Индексация QDRANT
/// Каждая строка превращается в вектор и уезжает в базу вместе с текстом и кодом.
/// Делается один раз, а не на каждый вопрос.
static void create_qdrant_index(McpClient mcp, QdrantEmbeddingStore store, EmbeddingModel embedder) {
    List<String> showBase = getBase(mcp);
    for (String line : showBase) {
        String code = line.split("\\s+", 2)[0];
        TextSegment segment = TextSegment.from(line, Metadata.from("code", code));
        store.add(embedder.embed(segment).content(), segment);
    }
    IO.println("  Проиндексировано записей: " + showBase.size()
            + ", размерность вектора: " + QDRANT_DIMENSIONS);
}

/// Поиск по смыслу в Qdrant. Возвращает справку из близких записей
/// или пустую строку, если ничего не нашлось или поиск сломался —
/// тогда агент работает только через инструменты.
/// Вопрос превращается в вектор тем же способом, что и записи, —
/// иначе сравнивать было бы нечего.
static String ragSearch(QdrantEmbeddingStore store, EmbeddingModel embedder, String question)
{
    if (store == null || embedder == null) {
        return "";   // Qdrant недоступен — агент работает только через инструменты
    }
    try {
        Embedding asked = embedder.embed(question).content();

        List<EmbeddingMatch<TextSegment>> found = store.search(
                EmbeddingSearchRequest.builder()
                        .queryEmbedding(asked)
                        .maxResults(RAG_MAX_RESULTS)
                        .minScore(RAG_MIN_SCORE)
                        .build()).matches();

        found.forEach(match ->
                IOPrint("  [поиск ] %s близость %.2f".formatted(match.embedded().metadata()
                        .getString("code"), match.score())));
        if (found.isEmpty()) {
            IOPrint("  [поиск ] Ничего ближе порога не нашлось");
            return "";
        }

        StringBuilder sb = new StringBuilder(
                "\n\nУмный поиск по базе нашёл близкие по смыслу записи "
                        + "(это справка, основные данные всё равно бери из инструментов):\n");
        for (var match : found) {
            sb.append("  близость ").append(String.format("%.2f", match.score()))
                    .append(": ").append(match.embedded().text()).append("\n");
        }
        return sb.toString();
    } catch (Exception failure) {
        // поиск упал — агент не должен падать вместе с ним
        IOPrint("  [ошибка поиска] " + rootMessage(failure));
        return "";
    }
}

/// Обработчики HTTP
static void respond(HttpExchange exchange, int code, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(code, bytes.length);
    try (var out = exchange.getResponseBody()) {
        out.write(bytes);
    }
}

/// Формирует JSON-ответ с полем "reply" для клиента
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

/// Обработчик POST /api/chat: принимает вопрос, извлекает факты,
/// делает RAG-поиск, вызывает агента и возвращает ответ
static void handlePost(
        HttpExchange exchange,
        WebDesk desk,
        FactExtractor extractor,
        Map<String, List<String>> factsByStudent,
        Set<String> activeStudentIds,
        QdrantEmbeddingStore store,
        EmbeddingModel embedder,
        McpClient mcp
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
            String answer = "{\"error\":\"Номер студенческого билета должен состоять ровно из 6 цифр\"}";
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

        // имя студента берём с сервера на каждый запрос: всегда актуально
        String studentName = requestStudentName(mcp, studentId);
        if (!studentName.isBlank()) {
            IOPrint("  [лицо  ] Студент по билету " + studentId + ": " + studentName);
        }
        message = "Номер студенческого билета: " + studentId
                + (studentName.isBlank() ? "" : ". Имя студента: " + studentName)
                + ". " + message;
        IOPrint("  [запрос] " + message);

        // далее обработка запроса
        try {
            // выбираем факты из сообщения ollama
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
            newFacts.add("Имя студента: " + studentName);
            // убираем дубли (без учёта регистра сообщений)
            List<String> finalFacts = deleteDuplicatesNormalized(newFacts);

            // формируем итоговый список фактов, заявленный в объявлении агента
            factsByStudent.put(studentId, new ArrayList<>(finalFacts));

            // после обновления фактов сохраняем факты по номеру студенческого билета
            FactsArchive.Result saved = FactsArchive.save(studentId, factsByStudent.get(studentId));
            if (!saved.ok()) {
                // разблокируем номер студента, запрос слетел
                activeStudentIds.remove(studentId);
                respond(exchange, 500, stringToReply("{\"error\":\"" + saved.error() + "\"}"));
                return;
            }
            IOPrint("  [факты ] Записано: " + factsByStudent.get(studentId).size());

            // новый запрос — запреты и одобрения обнуляются
            // только у этого студента, у остальных не трогаем
            deniedFor(studentId).clear();
            approvedFor(studentId).clear();

            // умный поиск для этого запроса: справка ляжет в системную
            // инструкцию агента (по студентам, как запреты и одобрения)
            RAG_BY_STUDENT.put(studentId, ragSearch(store, embedder, message));

            // формируем запрос к модели, и получаем ответ
            ChatReply answer = new ChatReply(desk.ask(studentId, message));
            IOPrint("  [ответ ] " + answer);
            // преобразуем ответ в JSON и отвечаем
            respond(exchange, 200, JSON.writeValueAsString(answer));
        } finally {
            // разблокируем номер студента, запрос выполнен
            activeStudentIds.remove(studentId);
            // справка проживает ровно один ответ, как запреты и одобрения
            RAG_BY_STUDENT.remove(studentId);
        }
    } catch (Exception failure) {
        IOPrint("  [ошибка] " + failure.getMessage());
        // отсылаем ответ
        respond(exchange, 500, stringToReply("{\"error\":\"ошибка чтения запроса\"}"));
    }
}

/// Возвращает список новых фактов (обёртка для будущей логики фильтрации)
private static List<String> getNewFacts(List<String> newFacts) {
    return newFacts;
}

/// Список ожидающих заявок для контролёра.
static void handleApprovalsGet(HttpExchange exchange) throws IOException {
    try {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, stringToReply("{\"error\":\"нужен GET\"}"));
            return;
        }
        var list = Approvals.PENDING.values().stream()
                .sorted(Comparator.comparing(Approvals.Pending::createdAt))
                .toList();
        respond(exchange, 200, JSON.writeValueAsString(list));
    } catch (Exception failure) {
        IOPrint("  [ошибка approvals] " + failure);
        respond(exchange, 500, stringToReply(
                "{\"error\":\"не удалось сформировать список заявок\"}"));
    }
}

/// Решение контролёра по заявке.
@JsonIgnoreProperties(ignoreUnknown = true)
record DecisionRequest(String id, Boolean approved) {}
static void handleApprovalPost(HttpExchange exchange) throws IOException {
    try {
        // Только POST: всё остальное — понятная ошибка, а не обрыв соединения.
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, stringToReply("{\"error\":\"нужен POST\"}"));
            return;
        }

        // Читаем тело запроса: некорректный JSON — ошибка 400.
        DecisionRequest decision;
        try {
            decision = JSON.readValue(exchange.getRequestBody(), DecisionRequest.class);
        } catch (IOException malformed) {
            respond(exchange, 400, stringToReply("{\"error\":\"некорректный JSON\"}"));
            return;
        }

        // Оба поля обязательны: id — строка, approved — true/false.
        if (decision.id() == null || decision.id().isBlank() || decision.approved() == null) {
            respond(exchange, 400, stringToReply(
                    "{\"error\":\"нужны поля id и approved (true/false)\"}"));
            return;
        }

        // Передаём решение в ворота. Если заявки уже нет — 404:
        // решена ранее, протухла по тайм-ауту или id выдуман.
        boolean delivered = Approvals.decide(decision.id(), decision.approved());
        respond(exchange, delivered ? 200 : 404,
                stringToReply(delivered
                        ? "{\"reply\":\"решение принято\"}"
                        : "{\"error\":\"заявка не найдена или уже решена\"}"));

    } catch (Exception failure) {
        // Любая другая ошибка — не обрыв соединения, а видимый 500.
        IOPrint("  [ошибка approval] " + failure);
        respond(exchange, 500, stringToReply(
                "{\"error\":\"внутренняя ошибка обработки решения\"}"));
    }
}

/// Полная выгрузка одной области из MCP-сервера через showBase.
/// Только POST с JSON вида {"area":"ALL","key":"..."}: без ключа база не отдаётся.
/// POST /api/base с {"area":"ACCIDENTS","key":"..."} →
/// {"area":"ACCIDENTS","count":3,"records":["A-01 «...»: ...", ...]}
/// area=ALL — все пять областей подряд, заголовки вида "=== USERS ===".
/// Вызов идёт напрямую к MCP-серверу, минуя модель и подтверждалку.
/// Обработчик удаления переписки
static void handleDeleteInfo(HttpExchange exchange, Set<String> activeStudentIds)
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
        answer = "{\"error\":\"Ожидается: /api/delete/nnnnnn\"}";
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

/// Обработчик получения информации о студенте
static void handleGetInfo(HttpExchange exchange) throws IOException {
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
        answer = "{\"error\":\"Ожидается: /api/info/nnnnnn\"}";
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
        return Path.of("pr962-facts-" + studentID + ".json");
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
        return Path.of("pr962-dialog-" + studentID + ".json");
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

///
/// Далее идут служебные программы - утилиты
///

/// Проверка строки на наличие в ней значения
static boolean filled(String value) {
    return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.strip());
}

/// Выделение номера студента из строки
static String extractStudentId(String input) {
    if (input == null || input.isBlank()) {
        return "";
    }
    // Ищем ровно 6 цифр
    // \b — граница слова, чтобы не захватить S12345 и т.п.
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\b\\d{6}\\b");
    java.util.regex.Matcher matcher = pattern.matcher(input.toUpperCase());

    if (matcher.find()) {
        return matcher.group();
    } else {
        return "";
    }
}

/// Выделение номера студента из списка строк (берется первый номер в списке)
static String extractStudentId(List<String> facts){
    return facts.stream()
            .map(fact -> extractStudentId(fact))
            .filter(code -> !code.isBlank())
            .findFirst()
            .orElse("");
}

/// Удаление дубликатов строк из списка без учёта регистра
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

/// Вывод в терминал информации с указанием времени
static void IOPrint(String message){
    if (PRINT_DEBUG_INFO && !(message == null || message.isEmpty())){
        IO.println(LocalDateTime.now().format(TIME_FORMATTER) + " " + message);
    }
}


