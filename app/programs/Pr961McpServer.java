/// MCP-сервер инструментов школы: отдельностоящий сервис.
///
/// Данные хранятся в единой карте областей BASE, доступ к ним идёт
/// только через getDataMap(area). Пять однотипных инструментов собраны
/// из таблицы спецификаций TOOLS: и список для tools/list, и обработка
/// в tools/call генерируются из одних и тех же описаний.
///
/// Два служебных инструмента showBase и showLog описаны явно —
/// их параметры отличаются, поэтому они не входят в TOOLS.
/// Лог обращений хранится в памяти как JSON-записи
/// вида {"service": "...", "params": {...}} и выдаётся showLog'ом
/// за период в виде JSON-массива, готового к разбору на клиенте.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executors;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/// Qdrant + Ollama для семантического поиска
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections;

static final int PORT = 8385;

/// Константы: URL и модель для эмбеддингов, параметры Ollama и Qdrant (совпадают с Pr962)
static final String EMBED_URL = "http://localhost:11434";
static final String EMBED_MODEL = "bge-m3";
static final int QDRANT_DIMENSIONS = 1024;
static final String QDRANT_COLLECTION = "instruments-base";
static final String QDRANT_HOST = "localhost";
static final int QDRANT_PORT = 6334;
static final int RAG_MAX_RESULTS = 2;
static final double RAG_MIN_SCORE = 0.7;

/// Хранилище эмбеддингов — инициализируется в loadServerData
static QdrantEmbeddingStore EMBEDDING_STORE;
static EmbeddingModel EMBEDDER;

/// Десериализация и сборка JSON для JSON-RPC протокола MCP
static final ObjectMapper JSON = new ObjectMapper();

/// Запись в базе данных: код — {название, текст}
record ServerRecord(String title, String text) {}

/// Допустимые области данных, в порядке выгрузки для ALL
static final List<String> AREAS =
        List.of("USERS", "MODULES", "WEBINARS", "RULES", "ACCIDENTS");

/// Подписи областей для итогового отчёта загрузки
static final Map<String, String> AREA_LABEL = Map.of(
        "USERS",     "пользователей",
        "MODULES",   "модулей",
        "WEBINARS",  "вебинаров",
        "RULES",     "правил",
        "ACCIDENTS", "инцидентов");

/// Спецификация однотипного инструмента: имя, имя поля запроса, область
/// данных и все тексты, которые раньше были размазаны по toolsList
record ToolSpec(String name, String field, String area,
                String description, String fieldDescription, String missing) {}

/// Спецификация семантического поиска
static final ToolSpec SEMANTIC_TOOL = new ToolSpec(
        "semanticSearch", "query", "ALL",
        "Возвращает записи, близкие по смыслу к запросу. "
                + "Ищет по названию и тексту всех областей.",
        "Текстовый запрос на русском языке, например: правила безопасности",
        "по запросу ничего не найдено");

/// Список инструментов
static final List<ToolSpec> TOOLS = List.of(
        new ToolSpec("userInfo", "userId", "USERS",
                "Возвращает номер студенческого билета, "
                        + " имя и специализацию студента"
                        + " по номеру билета, словам в имени или словам в описании специализации.",
                "Номер студенческого билета: шесть цифр, например: 123456",
                "студент с таким номером билета не зарегистрирован"),
        new ToolSpec("moduleInfo", "moduleId", "MODULES",
                "Возвращает код, название и состояние модуля курса"
                        + " по его коду, словам в названии или словам в описании курса.",
                "Код модуля: «M-» и две цифры, например M-02",
                "модуля с таким кодом нет в плане курса"),
        new ToolSpec("webinarInfo", "webinarId", "WEBINARS",
                "Возвращает код, название и состояние вебинара"
                        + " по его коду, словам в названии или словам в описании вебинара.",
                "Код вебинара: «W-» и две цифры, например W-07",
                "вебинара с таким кодом нет в расписании"),
        new ToolSpec("ruleInfo", "ruleId", "RULES",
                "Возвращает код, название и текст правила"
                        + " по его коду, словам в названии или словам в описании правила.",
                "Код правила: «R-» и две цифры, например R-05",
                "правила с таким кодом не существует"),
        new ToolSpec("accidentInfo", "accidentId", "ACCIDENTS",
                "Возвращает код, название и текст инцидента "
                        + " по его коду, словам в названии или словам в описании инцидента.",
                "Код инцидента: «A-» и две цифры, например A-02",
                "инцидента с таким кодом не существует"));

/// Быстрый поиск спецификации по имени инструмента
static Map<String, ToolSpec> TOOL_BY_NAME = new LinkedHashMap<>();

/// Секретный ключ, который проверяется при доступе к MCP.
static final String SECRET_KEY = "qwert1234";

/// Все данные школы: область → (код → запись). Заполняется при загрузке.
static Map<String, Map<String, ServerRecord>> BASE;

/// MAIN
void main() throws Exception {
    // инициализация таблицы инструментов
    TOOLS.forEach(spec -> TOOL_BY_NAME.put(spec.name(), spec));
    TOOL_BY_NAME.put(SEMANTIC_TOOL.name(), SEMANTIC_TOOL);

    // загрузка данных из файла
    loadServerData();

    // создание MCP - сервера
    var server = HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/mcp", exchange -> mcp(exchange));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

    // запуск сервера
    server.start();

    IO.println("Инструменты школы слушают http://localhost:" + PORT + "/mcp");
    IO.println("\nОстановить — Ctrl+C\n");
}

/// Весь серверный транспорт. Под HTTP протокол MCP — это JSON-RPC: три метода
/// плюс уведомление, на которое отвечать не нужно.
static void mcp(HttpExchange exchange) throws IOException {
    JsonNode request = JSON.readTree(exchange.getRequestBody());
    String method = request.path("method").asText("");
    JsonNode id = request.path("id");
    JsonNode params = request.path("params");

    // ping — служебная проверка живости: отвечаем пустым result сразу,
    // без маршрутизации и без попадания в лог
    if ("ping".equals(method)) {
        ObjectNode reply = JSON.createObjectNode();
        reply.put("jsonrpc", "2.0");
        reply.set("id", id);
        reply.putObject("result");
        respond(exchange, JSON.writeValueAsString(reply));
        return;
    }

    // Регистрируем все обращения кроме ping (см. выше)
    String service = describeService(method, params);
    logCall(service, paramsOf(method, params));
    printMessage(service);

    // Уведомления идут без идентификатора и ответа не требуют.
    if (!request.has("id")) {
        exchange.sendResponseHeaders(202, -1);
        exchange.close();
        return;
    }

    ObjectNode result = switch (method) {
        case "initialize" -> initialize();
        case "tools/list" -> toolsList();
        case "tools/call" -> toolsCall(params);
        default -> null;
    };

    ObjectNode reply = JSON.createObjectNode();
    reply.put("jsonrpc", "2.0");
    reply.set("id", id);
    if (result == null) {
        ObjectNode error = reply.putObject("error");
        error.put("code", -32601);
        error.put("message", "метод не поддерживается: " + method);
    } else {
        reply.set("result", result);
    }
    respond(exchange, JSON.writeValueAsString(reply));
}

/// Рукопожатие: версия протокола, что умеем и кто мы такие.
static ObjectNode initialize() {
    ObjectNode result = JSON.createObjectNode();
    result.put("protocolVersion", "2026-12-15");
    result.putObject("capabilities").putObject("tools");
    ObjectNode info = result.putObject("serverInfo");
    info.put("name", "school-tools-http");
    info.put("version", "1.0.1");

    return result;
}

/// Список инструментов собирается из таблицы TOOLS, без пяти копий кода.
/// Все инструменты описаны явно: TOOLS + semanticSearch + showBase + showLog.
static ObjectNode toolsList() {
    ObjectNode result = JSON.createObjectNode();
    var tools = result.putArray("tools");

    for (ToolSpec spec : TOOLS) {
        ObjectNode tool = tools.addObject();
        tool.put("name", spec.name());
        tool.put("description", spec.description());
        ObjectNode schema = tool.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode field = schema.putObject("properties").putObject(spec.field());
        field.put("type", "string");
        field.put("description", spec.fieldDescription());
        schema.putArray("required").add(spec.field());
    }

    // семантический поиск — отдельный инструмент
    ObjectNode sTool = tools.addObject();
    sTool.put("name", SEMANTIC_TOOL.name());
    sTool.put("description", SEMANTIC_TOOL.description());
    ObjectNode sSchema = sTool.putObject("inputSchema");
    sSchema.put("type", "object");
    ObjectNode sField = sSchema.putObject("properties").putObject(SEMANTIC_TOOL.field());
    sField.put("type", "string");
    sField.put("description", SEMANTIC_TOOL.fieldDescription());
    sSchema.putArray("required").add(SEMANTIC_TOOL.field());

    // showBase — выгрузка всех записей области
    ObjectNode bTool = tools.addObject();
    bTool.put("name", "showBase");
    bTool.put("description",
            "Выгружает все записи указанной области (или ALL). "
                    + "Требует секретный ключ доступа.");
    ObjectNode bSchema = bTool.putObject("inputSchema");
    bSchema.put("type", "object");
    ObjectNode bProps = bSchema.putObject("properties");
    ObjectNode bArea = bProps.putObject("area");
    bArea.put("type", "string");
    bArea.put("description", "Имя области: USERS, MODULES, WEBINARS, RULES, ACCIDENTS, ALL");
    ObjectNode bKey = bProps.putObject("key");
    bKey.put("type", "string");
    bKey.put("description", "Секретный ключ доступа");
    bSchema.putArray("required").add("area");
    bSchema.putArray("required").add("key");

    // showLog — журнал обращений за период
    ObjectNode lTool = tools.addObject();
    lTool.put("name", "showLog");
    lTool.put("description",
            "Возвращает JSON-массив записей журнала обращений за период. "
                    + "Требует секретный ключ доступа.");
    ObjectNode lSchema = lTool.putObject("inputSchema");
    lSchema.put("type", "object");
    ObjectNode lProps = lSchema.putObject("properties");
    ObjectNode lFrom = lProps.putObject("date_time_from");
    lFrom.put("type", "string");
    lFrom.put("description", "Начало периода: \"yyyy-MM-dd HH:mm\"");
    ObjectNode lTo = lProps.putObject("date_time_to");
    lTo.put("type", "string");
    lTo.put("description", "Конец периода: \"yyyy-MM-dd HH:mm\"");
    ObjectNode lKey = lProps.putObject("key");
    lKey.put("type", "string");
    lKey.put("description", "Секретный ключ доступа");
    lSchema.putArray("required").add("date_time_from");
    lSchema.putArray("required").add("date_time_to");
    lSchema.putArray("required").add("key");

    return result;
}

/// Маршрутизация вызовов. Пять однотипных инструментов идут через таблицу,
/// остальные — явная маршрутизация.
static ObjectNode toolsCall(JsonNode params) {
    String name = params.path("name").asText("");
    if ("showBase".equals(name)) {
        return showBase(params);
    }
    if ("showLog".equals(name)) {
        return showLog(params);
    }
    if ("semanticSearch".equals(name)) {
        return semanticSearch(params);
    }
    ToolSpec spec = TOOL_BY_NAME.get(name);
    if (spec == null) {
        return unknownTool();
    }
    return info(params, spec);
}

/// Служебный инструмент: выгрузка всех записей указанной области (или ALL). Требует секретный ключ.
static ObjectNode showBase(JsonNode params) {

    // 1. Безопасное извлечение параметров
    JsonNode args = params.path("arguments");
    if (args.isMissingNode()) {
        return textResult("Ошибка: поле 'arguments' отсутствует в запросе.");
    }

    String area = args.path("area").asText().trim().toUpperCase();
    String key = args.path("key").asText();

    printMessage("showBase(" + area + ")");

    // 2. Проверка ключа (приоритет)
    if (!SECRET_KEY.equals(key)) {
        ObjectNode result = textResult("ОТКАЗАНО: неверный ключ доступа.");
        result.put("isError", true);
        return result;
    }

    // 3. Обработка случая ALL: те же getDataMap, просто в цикле по областям
    if ("ALL".equals(area)) {
        StringBuilder all = new StringBuilder();
        for (String section : AREAS) {
            if (!all.isEmpty()) {
                all.append("\n");
            }
            all.append("=== ").append(section).append(" ===\n");
            appendSection(all, getDataMap(section));
        }
        return textResult(all.toString().strip());
    }

    // 4. Обработка конкретной области
    Map<String, ServerRecord> data = getDataMap(area);
    if (data == null) {
        return textResult("НЕИЗВЕСТНАЯ ОБЛАСТЬ: " + area
                + ". Допустимо: " + String.join(", ", AREAS) + ", ALL.");
    }
    if (data.isEmpty()) {
        return textResult("Записей нет.");
    }

    StringBuilder result = new StringBuilder();
    appendSection(result, data);
    return textResult(result.toString().strip());
}

/// Скрытый сервис выдачи лога обращений за период.
/// Параметры: date_time_from и date_time_to в формате "yyyy-MM-dd HH:mm",
/// key — тот же ключ доступа, что у showBase. Вызывается напрямую,
/// минуя модель: в tools/list не входит.
/// Ответ — JSON-массив записей вида {"service": "...", "params": {...}, "time": "..."},
/// упакованный в один текст, чтобы клиент разобрал его целиком.
static ObjectNode showLog(JsonNode params) {

    // 1. Безопасное извлечение параметров
    JsonNode args = params.path("arguments");
    if (args.isMissingNode()) {
        return textResult("Ошибка: поле 'arguments' отсутствует в запросе.");
    }

    String from = args.path("date_time_from").asText().trim();
    String to   = args.path("date_time_to").asText().trim();
    String key  = args.path("key").asText();

    printMessage("showLog(" + from + " … " + to + ")");

    // 2. Проверка ключа (приоритет, как у showBase)
    if (!SECRET_KEY.equals(key)) {
        ObjectNode result = textResult("ОТКАЗАНО: неверный ключ доступа.");
        result.put("isError", true);
        return result;
    }

    // 3. Обе границы обязательны: пустая строка — явная ошибка
    if (from.isBlank() || to.isBlank()) {
        ObjectNode result = textResult("ОШИБКА: нужны поля date_time_from "
                + "и date_time_to в формате \"yyyy-MM-dd HH:mm\".");
        result.put("isError", true);
        return result;
    }

    // 4. Выборка. IllegalArgumentException от getLog (битый формат границ)
    //    превращаем в isError-ответ, а не в падение обработчика
    List<ObjectNode> entries;
    try {
        entries = getLog(from, to);
    } catch (IllegalArgumentException malformed) {
        ObjectNode result = textResult("ОШИБКА: " + malformed.getMessage());
        result.put("isError", true);
        return result;
    }

    if (entries.isEmpty()) {
        return textResult("Записей за период " + from + " … " + to + " нет.");
    }

    // массив записей сериализуем в один текст: без переводов строк внутри,
    // чтобы клиент мог разобрать его целиком одним readTree
    ArrayNode records = JSON.createArrayNode();
    entries.forEach(records::add);
    return textResult(records.toString());
}

/// Вспомогательная: собираем все записи одной области в одну строку.
/// Дописывает все записи одной области: одна запись — одна строка
static void appendSection(StringBuilder sb, Map<String, ServerRecord> data) {
    data.forEach((code, record) ->
            sb.append(code).append(" «").append(record.title())
                    .append("»: ").append(record.text()).append("\n"));
}

/// Единственная точка доступа к данным: по имени области возвращает её карту.
static Map<String, ServerRecord> getDataMap(String area) {
    return BASE.get(area);
}

/// Ответ MCP: сборка ответа MCP с текстом — общая для всех инструментов
static ObjectNode textResult(String text) {
    ObjectNode result = JSON.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", false);
    return result;
}

/// Поиск по одной области: точный код или семантический поиск.
static ObjectNode info(JsonNode params, ToolSpec spec) {
    String query = params.path("arguments").path(spec.field()).asText("");
    Map<String, ServerRecord> data = getDataMap(spec.area());
    ServerRecord exact = data.get(query);

    printMessage(spec.name() + "(" + query + ")");

    if (exact != null) {
        return textResult(query + " «" + exact.title() + "»: " + exact.text());
    }

    // точного совпадения нет — семантический поиск через Qdrant
    if (EMBEDDING_STORE == null || EMBEDDER == null) {
        return textResult("НЕ НАЙДЕН — точного кода нет. "
                + "Семантический поиск недоступен. Доступные коды: "
                + String.join(", ", data.keySet()));
    }

    try {
        Embedding asked = EMBEDDER.embed(query).content();
        List<EmbeddingMatch<TextSegment>> found = EMBEDDING_STORE.search(
                EmbeddingSearchRequest.builder()
                        .queryEmbedding(asked)
                        .maxResults(RAG_MAX_RESULTS)
                        .minScore(RAG_MIN_SCORE)
                        .build()).matches();

        if (found.isEmpty()) {
            return textResult("НЕ НАЙДЕН — по смыслу ничего не подошло. "
                    + "Доступные коды: " + String.join(", ", data.keySet()));
        }

        // фильтруем по области: Qdrant ищет по всей базе, нужен только spec.area()
        var hits = found.stream()
                .filter(m -> spec.area().equals(m.embedded().metadata().getString("area")))
                .toList();

        if (hits.isEmpty()) {
            return textResult("НЕ НАЙДЕН — по смыслу ничего не подошло. "
                    + "Доступные коды: " + String.join(", ", data.keySet()));
        }

        switch (hits.size()) {
            case 1 -> {
                var entry = hits.getFirst();
                String code = entry.embedded().metadata().getString("code");
                String text = entry.embedded().text();
                return textResult(code + " «" + text.split(" «", 2)[1].split("»:", 2)[0] + "»: " + text.split("»:", 2)[1]);
            }
            default -> {
                var codes = hits.stream()
                        .map(m -> m.embedded().metadata().getString("code")
                                + " «" + m.embedded().text().split(" «", 2)[1].split("»:", 2)[0] + "»")
                        .reduce((a, b) -> a + "; " + b);
                return textResult("Подошло несколько записей, уточните код: " + codes.orElse(""));
            }
        }
    } catch (Exception e) {
        return textResult("НЕ НАЙДЕН — ошибка поиска: " + rootCause(e) + ". "
                + "Доступные коды: " + String.join(", ", data.keySet()));
    }
}

/// Семантический поиск через Qdrant.
static ObjectNode semanticSearch(JsonNode params) {
    if (EMBEDDING_STORE == null || EMBEDDER == null) {
        return textResult("Семантический поиск недоступен. Проверьте Ollama и Qdrant.");
    }

    String query = params.path("arguments").path("query").asText("");
    if (query.isBlank()) {
        return textResult("Нужно поле query — текстовый запрос на русском.");
    }

    printMessage("semanticSearch(" + query + ")");

    try {
        Embedding asked = EMBEDDER.embed(query).content();
        List<EmbeddingMatch<TextSegment>> found = EMBEDDING_STORE.search(
                EmbeddingSearchRequest.builder()
                        .queryEmbedding(asked)
                        .maxResults(RAG_MAX_RESULTS)
                        .minScore(RAG_MIN_SCORE)
                        .build()).matches();

        if (found.isEmpty()) {
            return textResult("НЕ НАЙДЕНО — по смыслу ничего не подошло.");
        }

        StringBuilder sb = new StringBuilder();
        for (var match : found) {
            sb.append(String.format("  близость %.2f: %s\n",
                    match.score(), match.embedded().text()));
        }
        return textResult(sb.toString().strip());
    } catch (Exception e) {
        return textResult("Ошибка поиска: " + rootCause(e));
    }
}

/// Ответ для неизвестного инструмента: isError = true
static ObjectNode unknownTool() {
    ObjectNode result = JSON.createObjectNode();
    result.putArray("content").addObject()
            .put("type", "text")
            .put("text", "НЕИЗВЕСТНЫЙ ИНСТРУМЕНТ.");
    result.put("isError", true);
    return result;
}

/// Отправка HTTP-ответа: код 200, Content-Type: application/json
static void respond(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(200, bytes.length);
    try (var out = exchange.getResponseBody()) {
        out.write(bytes);
    }
}

/// Загрузка данных сервера из файла pr961-server-data.json.
/// Формат: массив записей { area, code, title, text }.
static void loadServerData() throws IOException {
    IO.println("Загрузка данных из файла");
    Path file = Path.of("pr961-server-data.json");

    if (!Files.exists(file)) {
        throw new IllegalStateException("файл данных не найден: "
                + file.toAbsolutePath()
                + " (текущая папка: " + Path.of("").toAbsolutePath() + ")");
    }

    JsonNode root = JSON.readTree(Files.readString(file));

    Map<String, Map<String, ServerRecord>> areas = new LinkedHashMap<>();
    AREAS.forEach(area -> areas.put(area, new LinkedHashMap<>()));

    for (JsonNode item : root) {
        String area = required(item, "area");
        String code = required(item, "code");
        String title = required(item, "title");
        String text = required(item, "text");

        Map<String, ServerRecord> target = areas.get(area);
        if (target == null) {
            throw new IllegalStateException("строка с кодом " + code
                    + ": неизвестная область '" + area + "'");
        }
        if (target.containsKey(code)) {
            throw new IllegalStateException("в области " + area
                    + " дублируется код " + code);
        }
        target.put(code, new ServerRecord(title, text));
    }

    BASE = areas;

    IO.println("Загружено записей: "
            + AREAS.stream()
            .map(area -> BASE.get(area).size() + " " + AREA_LABEL.get(area))
            .collect(Collectors.joining(", "))
            + '\n');

    // семантический поиск
    initSemanticSearch();
}

/// Инициализация Qdrant + Ollama для семантического поиска.
static void initSemanticSearch() {
    try {
        IO.println("\nИнициализация семантического поиска...");

        // модель встраивания
        EMBEDDER = OllamaEmbeddingModel.builder()
                .baseUrl(EMBED_URL)
                .modelName(EMBED_MODEL)
                .build();

        // пересоздаём коллекцию для воспроизводимости
        try (var client = new QdrantClient(
                QdrantGrpcClient.newBuilder(QDRANT_HOST, QDRANT_PORT, false).build())) {
            if (client.collectionExistsAsync(QDRANT_COLLECTION).get()) {
                client.deleteCollectionAsync(QDRANT_COLLECTION).get();
            }
            client.createCollectionAsync(QDRANT_COLLECTION,
                    Collections.VectorParams.newBuilder()
                            .setSize(QDRANT_DIMENSIONS)
                            .setDistance(Collections.Distance.Cosine)
                            .build()).get();
        }

        EMBEDDING_STORE = QdrantEmbeddingStore.builder()
                .host(QDRANT_HOST)
                .port(QDRANT_PORT)
                .collectionName(QDRANT_COLLECTION)
                .build();

        // индексируем все записи
        int count = 0;
        for (Map.Entry<String, Map<String, ServerRecord>> areaEntry : BASE.entrySet()) {
            for (Map.Entry<String, ServerRecord> entry : areaEntry.getValue().entrySet()) {
                String code = entry.getKey();
                ServerRecord record = entry.getValue();
                String text = code + " \u00AB" + record.title() + "\u00BB: " + record.text();
                TextSegment segment = TextSegment.from(text,
                        Metadata.from(Map.of("code", code, "area", areaEntry.getKey())));
                EMBEDDING_STORE.add(EMBEDDER.embed(segment).content(), segment);
                count++;
            }
        }
        IO.println("  Проиндексировано записей: " + count
                + ", размерность вектора: " + QDRANT_DIMENSIONS);
        IO.println("  Семантический поиск активирован");
    } catch (Exception e) {
        IO.println("  Семантический поиск недоступен: " + rootCause(e));
        IO.println("  Запустите Ollama и Qdrant: docker compose -f infra/qdrant-compose.yml up");
    }
}

/// Извлекает самую глубокую причину исключения
static String rootCause(Throwable e) {
    Throwable cause = e;
    while (cause.getCause() != null) cause = cause.getCause();
    return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
}

/// Обязательное поле строки: отсутствие или пустота — ошибка данных, а не пустая строка.
static String required(JsonNode item, String field) {
    JsonNode value = item.path(field);
    if (value.isMissingNode() || value.asText("").isBlank()) {
        throw new IllegalStateException("в записи отсутствует или пусто поле '"
                + field + "'");
    }
    return value.asText();
}

/// Процедуры поддержки ведения лога сервера.

/// формат ключа лога: время с точностью до десятитысячных секунды
static final DateTimeFormatter LOG_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss:SSSS")
                .withZone(ZoneId.systemDefault());;

/// Лог обращений: время → JSON-запись вида {"service":"...","params":{...}}.
/// ConcurrentSkipListMap — потокобезопасная отсортированная карта:
/// виртуальные потоки сервера могут писать одновременно,
/// а сортировка нужна для выборки «с … по …». Умирает вместе с сервером.
static final NavigableMap<String, String> CALL_LOG = new ConcurrentSkipListMap<>();

/// Записывает в лог одно обращение: время — ключ,
/// JSON-запись {service, params} — значение.
static void logCall(String service, JsonNode params) {
    ObjectNode entry = JSON.createObjectNode();
    entry.put("service", service);
    entry.set("params", params);
    String value = entry.toString();

    String key = LocalDateTime.now().format(LOG_FORMAT);
    // при совпадении времени до десятитысячной сдвигаем дробную часть на 1,
    // иначе ConcurrentSkipListMap молча перезаписал бы запись
    synchronized (LOG_FORMAT) {
        while (CALL_LOG.containsKey(key)) {
            int fraction = Integer.parseInt(key.substring(key.length() - 4)) + 1;
            key = key.substring(0, key.length() - 4) + String.format("%04d", fraction);
        }
        CALL_LOG.put(key, value);
    }
}

/// Все записи лога между «from» и «to» включительно в виде JSON-объектов
/// с полями time, service, params. Формат границ: "yyyy-MM-dd HH:mm".
static List<ObjectNode> getLog(String from, String to) {
    if (!from.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")
            || !to.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")) {
        throw new IllegalArgumentException(
                "границы времени должны быть в формате \"yyyy-MM-dd HH:mm\"");
    }

    List<ObjectNode> entries = new ArrayList<>();
    CALL_LOG.subMap(from, true, to + ":59:9999", true).forEach((key, value) -> {
        try {
            ObjectNode entry = (ObjectNode) JSON.readTree(value);
            entry.put("time", key);
            entries.add(entry);
        } catch (Exception broken) {
            // битая запись не должна ронять выдачу лога
        }
    });
    return entries;
}

/// Имя сервиса для лога: для tools/call — метод и имя инструмента.
static String describeService(String method, JsonNode params) {
    if ("tools/call".equals(method)) {
        String name = params.path("name").asText("");
        if ("semanticSearch".equals(name)) {
            return "semanticSearch " + params.path("arguments").path("query").asText("");
        }
        return "tools/call " + name;
    }
    return method;
}

/// Параметры для лога: для tools/call — только arguments,
/// для остальных методов — params как есть.
/// Поле key всегда заменяется на «******», чтобы секрет не попадал в лог.
static JsonNode paramsOf(String method, JsonNode params) {
    JsonNode args = "tools/call".equals(method)
            ? params.path("arguments")
            : params;

    if (args.isMissingNode()) {
        return JSON.createObjectNode();
    }

    // копия, чтобы не менять оригинальный запрос
    ObjectNode masked = args.deepCopy();
    if (masked.has("key")) {
        masked.put("key", "******");
    }
    // query в semanticSearch не секретен, но для единообразия
    // можно оставить как есть — это текстовый запрос пользователя
    return masked;
}

/// вывод в терминал информации с указанием времени
static void printMessage(String message) {
    // semanticSearch не печатать отдельно — он уже в info()
    if (message.startsWith("semanticSearch")) return;
    IO.println("  [" + LocalDateTime.now().format(LOG_FORMAT) + "] " + message);
}
