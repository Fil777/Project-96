/// MCP-сервер инструментов школы: отдельностоящий сервис.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

static final int PORT = 8385;

static final ObjectMapper JSON = new ObjectMapper();

record ServerRecord(String title, String text) {}

static Map<String, ServerRecord> USERS;
static Map<String, ServerRecord> MODULES;
static Map<String, ServerRecord> WEBINARS;
static Map<String, ServerRecord> RULES;
static Map<String, ServerRecord> ACCIDENTS;

void main() throws Exception {
    // загрузка данных из файла
    IO.println("[сервер] загрузка данных");
    loadServerData();

    // создание MCP - сервера
    var server = HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/mcp", exchange -> mcp(exchange));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

    // запуск сервера
    server.start();

    IO.println("[сервер] инструменты школы слушают http://localhost:" + PORT + "/mcp");
    IO.println("\nОстановить — Ctrl+C\n");
}

/// Весь серверный транспорт. Под HTTP протокол MCP — это JSON-RPC: три метода
/// плюс уведомление, на которое отвечать не нужно.
static void mcp(HttpExchange exchange) throws IOException {
    JsonNode request = JSON.readTree(exchange.getRequestBody());
    String method = request.path("method").asText("");
    JsonNode id = request.path("id");

    // Уведомления идут без идентификатора и ответа не требуют.
    if (!request.has("id")) {
        IO.println("  [сервер] уведомление: " + method);
        exchange.sendResponseHeaders(202, -1);
        exchange.close();
        return;
    }

    IO.println("  [сервер] вызов: " + method);
    ObjectNode result = switch (method) {
        case "initialize" -> initialize();
        case "tools/list" -> toolsList();
        case "tools/call" -> toolsCall(request.path("params"));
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

static ObjectNode toolsList() {
    ObjectNode result = JSON.createObjectNode();
    var tools = result.putArray("tools");

    ObjectNode user = tools.addObject();
    user.put("name", "userInfo");
    user.put("description", "Возвращает номер студенческого билета,"
            + " имя и специализацию студента"
            + " по номеру билета, словам в имени или словам в описании специализации.");
    ObjectNode userSchema = user.putObject("inputSchema");
    userSchema.put("type", "object");
    ObjectNode userField = userSchema.putObject("properties").putObject("userId");
    userField.put("type", "string");
    userField.put("description", "Номер студенческого билета: шесть цифр, например: 123456");
    userSchema.putArray("required").add("userId");

    ObjectNode module = tools.addObject();
    module.put("name", "moduleInfo");
    module.put("description", "Возвращает код, название и состояние модуля курса"
            + " по его коду, словам в названии или словам в описании курса.");
    ObjectNode moduleSchema = module.putObject("inputSchema");
    moduleSchema.put("type", "object");
    ObjectNode moduleField = moduleSchema.putObject("properties").putObject("moduleId");
    moduleField.put("type", "string");
    moduleField.put("description", "Код модуля: «M-» и две цифры, например M-02");
    moduleSchema.putArray("required").add("moduleId");

    ObjectNode webinar = tools.addObject();
    webinar.put("name", "webinarInfo");
    webinar.put("description", "Возвращает код, название и состояние вебинара"
            + " по его коду, словам в названии или словам в описании вебинара.");
    ObjectNode webinarSchema = webinar.putObject("inputSchema");
    webinarSchema.put("type", "object");
    ObjectNode webinarField = webinarSchema.putObject("properties").putObject("webinarId");
    webinarField.put("type", "string");
    webinarField.put("description", "Код вебинара: «W-» и две цифры, например W-07");
    webinarSchema.putArray("required").add("webinarId");

    ObjectNode rule = tools.addObject();
    rule.put("name", "ruleInfo");
    rule.put("description", "Возвращает код, название и текст правила"
            + " по его коду, словам в названии или словам в описании правила.");
    ObjectNode ruleSchema = rule.putObject("inputSchema");
    ruleSchema.put("type", "object");
    ObjectNode ruleField = ruleSchema.putObject("properties").putObject("ruleId");
    ruleField.put("type", "string");
    ruleField.put("description", "Код правила: «R-» и две цифры, например R-05");
    ruleSchema.putArray("required").add("ruleId");

    ObjectNode accident = tools.addObject();
    accident.put("name", "accidentInfo");
    accident.put("description", "Возвращает код, название и текст инцидента "
            + " по его коду, словам в названии или словам в описании инцидента.");
    ObjectNode accidentSchema = accident.putObject("inputSchema");
    accidentSchema.put("type", "object");
    ObjectNode accidentField = accidentSchema.putObject("properties").putObject("accidentId");
    accidentField.put("type", "string");
    accidentField.put("description", "Код инцидента: «A-» и две цифры, например A-02");
    accidentSchema.putArray("required").add("accidentId");

    /* прячем сервис. если раскомментарить, то будет виден в списке для всех
    ObjectNode fullBase = tools.addObject();
    fullBase.put("name", "fullBase");
    fullBase.put("description",
            "Возвращает список всех записей одной области: код, название и текст каждой. "
                    + "Область: USERS, MODULES, WEBINARS, RULES, ACCIDENTS или ALL (все области сразу). "
                    + "Требует секретный ключ доступа.");
    ObjectNode fullBaseSchema = fullBase.putObject("inputSchema");
    fullBaseSchema.put("type", "object");
    ObjectNode areaField = fullBaseSchema.putObject("properties")
            .putObject("area");
    areaField.put("type", "string");
    areaField.put("description",
            "Область данных: USERS, MODULES, WEBINARS, RULES или ACCIDENTS");
    fullBaseSchema.putArray("required").add("area").add("key");
    ObjectNode keyField = fullBaseSchema.putObject("properties")
            .putObject("key");
    keyField.put("type", "string");
    keyField.put("description", "Секретный ключ доступа");
    */
    return result;
}

static ObjectNode toolsCall(JsonNode params) {
    return switch (params.path("name").asText("")) {
        case "userInfo" -> info(params, "userId", "userInfo", USERS,
                "студент с таким номером билета не зарегистрирован");
        case "moduleInfo" -> info(params, "moduleId", "moduleInfo", MODULES,
                "модуля с таким кодом нет в плане курса");
        case "webinarInfo" -> info(params, "webinarId", "webinarInfo", WEBINARS,
                "вебинара с таким кодом нет в расписании");
        case "ruleInfo" -> info(params, "ruleId", "ruleInfo", RULES,
                "правила с таким кодом не существует");
        case "accidentInfo" -> info(params, "accidentId", "accidentInfo", ACCIDENTS,
                "инцидента с таким кодом не существует");
        case "fullBase" -> fullBase(params);
        default -> unknownTool();
    };
}
static final String FULLBASE_KEY = "qwert1234";

static ObjectNode fullBase(JsonNode params) {
    // 1. Безопасное извлечение параметров
    JsonNode args = params.path("arguments");
    if (args.isMissingNode()) {
        return textResult("Ошибка: поле 'arguments' отсутствует в запросе.");
    }

    String area = args.path("area").asText().trim().toUpperCase();
    String key = args.path("key").asText();

    IO.println("  [сервер] fullBase(" + area + ")");

    // 2. Проверка ключа (приоритет)
    if (!FULLBASE_KEY.equals(key)) {
        return textResult("ОТКАЗАНО: неверный ключ доступа.");
    }

    // 3. Обработка случая ALL
    if ("ALL".equals(area)) {
        StringBuilder all = new StringBuilder();

        List<String> sections = List.of("USERS", "MODULES", "WEBINARS", "RULES", "ACCIDENTS");

        for (String section : sections) {
            if (!all.isEmpty()) {
                all.append("\n");
            }
            all.append("=== ").append(section).append(" ===\n");

            Map<String, ServerRecord> dataMap = getDataMap(section);
            if (dataMap != null) {
                dataMap.forEach((code, record) ->
                        all.append(code).append(" «").append(record.title())
                                .append("»: ").append(record.text()).append("\n")
                );
            }
        }
        return textResult(all.toString().strip());
    }

    // 4. Обработка конкретной области
    Map<String, ServerRecord> data = getDataMap(area);
    if (data == null) {
        String validAreas = String.join(", ", List.of("USERS", "MODULES", "WEBINARS", "RULES", "ACCIDENTS"));
        return textResult("НЕИЗВЕСТНАЯ ОБЛАСТЬ: " + area + ". Допустимо: " + validAreas);
    }

    if (data.isEmpty()) {
        return textResult("Записей нет.");
    }

    StringBuilder result = new StringBuilder();
    data.forEach((code, record) ->
            result.append(code).append(" «").append(record.title()).append("»: ")
                    .append(record.text()).append("\n")
    );

    return textResult(result.toString().strip());
}

// Вспомогательный метод, чтобы не дублировать switch и не писать Map.entry вручную
private static Map<String, ServerRecord> getDataMap(String area) {
    return switch (area) {
        case "USERS"     -> USERS;
        case "MODULES"   -> MODULES;
        case "WEBINARS"  -> WEBINARS;
        case "RULES"     -> RULES;
        case "ACCIDENTS" -> ACCIDENTS;
        default          -> null;
    };
}

// сборка ответа MCP с текстом — общая для всех веток fullBase
static ObjectNode textResult(String text) {
    ObjectNode result = JSON.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", false);
    return result;
}

static ObjectNode info(JsonNode params,
                       String field,
                       String tool,
                       Map<String, ServerRecord> data,
                       String missing)
{
    String query = params.path("arguments").path(field).asText("");
    IO.println("  [сервер] " + tool + "(" + query + ")");

    String text;
    ServerRecord exact = data.get(query);
    if (exact != null) {
        text = query + " «" + exact.title() + "»: " + exact.text();
    } else {
        var hits = data.entrySet().stream()
                .filter(e -> matches(query, e.getValue()))
                .toList();

        text = switch (hits.size()) {
            case 0 -> "НЕ НАЙДЕН — " + missing + ". Доступные коды: "
                    + String.join(", ", data.keySet());
            case 1 -> {
                var entry = hits.getFirst();
                yield entry.getKey() + " «" + entry.getValue().title()
                        + "»: " + entry.getValue().text();
            }
            default -> "Подошло несколько записей, уточните код: " + hits.stream()
                    .map(e -> e.getKey() + " «" + e.getValue().title() + "»")
                    .reduce((a, b) -> a + "; " + b).orElse("");
        };
    }

    ObjectNode result = JSON.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", false);
    return result;
}

// каждое слово запроса усекаем до 6 букв и ищем эту основу.
// вместо морфологического анализатора
static boolean matches(String query, ServerRecord record) {
    String hay = (record.title() + " " + record.text()).toLowerCase();
    for (String word : query.toLowerCase().split("\\s+")) {
        String stem = word.length() > 6 ? word.substring(0, 6) : word;
        if (hay.contains(stem)) return true;
    }
    return false;
}

static ObjectNode unknownTool() {
    ObjectNode result = JSON.createObjectNode();
    result.putArray("content").addObject()
            .put("type", "text")
            .put("text", "НЕИЗВЕСТНЫЙ ИНСТРУМЕНТ.");
    result.put("isError", true);
    return result;
}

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
    Path file = Path.of("pr961-server-data.json");

    if (!Files.exists(file)) {
        throw new IllegalStateException("файл данных не найден: "
                + file.toAbsolutePath()
                + " (текущая папка: " + Path.of("").toAbsolutePath() + ")");
    }

    JsonNode root = JSON.readTree(Files.readString(file));
    Map<String, Map<String, ServerRecord>> areas = Map.of(
            "USERS",        new LinkedHashMap<>(),
            "MODULES",      new LinkedHashMap<>(),
            "WEBINARS",     new LinkedHashMap<>(),
            "RULES",        new LinkedHashMap<>(),
            "ACCIDENTS",    new LinkedHashMap<>());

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

    USERS = areas.get("USERS");
    MODULES = areas.get("MODULES");
    WEBINARS = areas.get("WEBINARS");
    RULES = areas.get("RULES");
    ACCIDENTS = areas.get("ACCIDENTS");

    IO.println("[сервер] загружено записей: "
            + USERS.size() + " пользователей, "
            + MODULES.size() + " модулей, "
            + WEBINARS.size() + " вебинаров, "
            + RULES.size() + " правил, "
            + ACCIDENTS.size() + " инцидентов"
            + '\n');
}

// Обязательное поле строки: отсутствие или пустота — ошибка данных, а не пустая строка.
static String required(JsonNode item, String field) {
    JsonNode value = item.path(field);
    if (value.isMissingNode() || value.asText("").isBlank()) {
        throw new IllegalStateException("в записи отсутствует или пусто поле '"
                + field + "'");
    }
    return value.asText();
}
