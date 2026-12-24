package server.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import server.data.*;
import shared.*;
import server.CallLog;

/// Реестр инструментов MCP-сервера.
public class ToolRegistry {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, ToolSpec> byName = new LinkedHashMap<>();
    private final SchoolDataStore dataStore;
    private final RagEngine ragEngine;
    private final AppConfig config;
    private final CallLog callLog;

    public ToolRegistry(SchoolDataStore dataStore, RagEngine ragEngine, AppConfig config, CallLog callLog) {
        this.dataStore = dataStore;
        this.ragEngine = ragEngine;
        this.config = config;
        this.callLog = callLog;
        registerBuiltIn();
    }

    private void registerBuiltIn() {
        register("userInfo", "userId", "USERS",
                "Возвращает номер студенческого билета, имя и специализацию студента"
                        + " по номеру билета, словам в имени или словам в описании специализации.",
                "Номер студенческого билета: шесть цифр, например: 123456",
                "студент с таким номером билета не зарегистрирован");
        register("moduleInfo", "moduleId", "MODULES",
                "Возвращает код, название и состояние модуля курса"
                        + " по его коду, словам в названии или словам в описании курса.",
                "Код модуля: «M-» и две цифры, например M-02",
                "модуля с таким кода нет в плане курса");
        register("webinarInfo", "webinarId", "WEBINARS",
                "Возвращает код, название и состояние вебинара"
                        + " по его коду, словам в названии или словам в описании вебинара.",
                "Код вебинара: «W-» и две цифры, например W-07",
                "вебинара с таким кода нет в расписании");
        register("ruleInfo", "ruleId", "RULES",
                "Возвращает код, название и текст правила"
                        + " по его коду, словам в названии или словам в описании правила.",
                "Код правила: «R-» и две цифры, например R-05",
                "правила с таким кода не существует");
        register("accidentInfo", "accidentId", "ACCIDENTS",
                "Возвращает код, название и текст инцидента "
                        + " по его коду, словам в названии или словам в описании инцидента.",
                "Код инцидента: «A-» и две цифры, например A-02",
                "инцидента с таким кода не существует");
        register("semanticSearch", "query", "ALL",
                "Возвращает записи, близкие по смыслу к запросу. "
                        + "Ищет по названию и тексту всех областей.",
                "Текстовый запрос на русском языке, например: правила безопасности",
                "по запросу ничего не найдено");
    }

    private void register(String name, String field, String area,
                          String description, String fieldDescription, String missing) {
        byName.put(name, new ToolSpec(name, field, area, description, fieldDescription, missing));
    }

    public ObjectNode listTools() {
        ObjectNode result = JSON.createObjectNode();
        var tools = result.putArray("tools");

        for (ToolSpec spec : byName.values()) {
            ObjectNode tool = tools.addObject();
            tool.put("name", spec.name());
            tool.put("description", spec.description());
            ObjectNode schema = tool.putObject("inputSchema");
            schema.put("type", "object");
            ObjectNode fieldNode = schema.putObject("properties").putObject(spec.field());
            fieldNode.put("type", "string");
            fieldNode.put("description", spec.fieldDescription());
            schema.putArray("required").add(spec.field());
        }

        // showBase
        ObjectNode bTool = tools.addObject();
        bTool.put("name", "showBase");
        bTool.put("description", "Выгружает все записи указанной области (или ALL). Требует секретный ключ доступа.");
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

        // showLog
        ObjectNode lTool = tools.addObject();
        lTool.put("name", "showLog");
        lTool.put("description", "Возвращает JSON-массив записей журнала обращений за период. Требует секретный ключ доступа.");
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

    public ObjectNode call(String name, JsonNode params) {
        if ("showBase".equals(name)) return showBase(params);
        if ("showLog".equals(name)) return showLog(params);
        ToolSpec spec = byName.get(name);
        if (spec == null) return unknownTool();
        return info(params, spec);
    }

    private ObjectNode info(JsonNode params, ToolSpec spec) {
        String query = params.path("arguments").path(spec.field()).asText("");
        Map<String, ServerRecord> data = dataStore.getDataMap(spec.area());
        ServerRecord exact = data.get(query);

        IO.println("  [" + LocalDateTime.now().format(CallLog.LOG_FORMAT) + "] "
                + spec.name() + "(" + query + ")");

        if (exact != null) {
            return textResult(query + " «" + exact.title() + "»: " + exact.text());
        }

        if (!ragEngine.active()) {
            return textResult("НЕ НАЙДЕН — точного кода нет. Семантический поиск недоступен. Доступные коды: "
                    + String.join(", ", data.keySet()));
        }

        List<RagEngine.RagHit> hits = ragEngine.search(query);
        hits = hits.stream().filter(m -> spec.area().equals(m.area())).toList();

        if (hits.isEmpty()) {
            return textResult("НЕ НАЙДЕН — по смыслу ничего не подошло. Доступные коды: "
                    + String.join(", ", data.keySet()));
        }

        switch (hits.size()) {
            case 1 -> {
                var hit = hits.get(0);
                String text = hit.text();
                return textResult(hit.code() + " «" + text.split(" «", 2)[1].split("»:", 2)[0] + "»: " + text.split("»:", 2)[1]);
            }
            default -> {
                var codes = hits.stream()
                        .map(m -> m.code() + " «" + m.text().split(" «", 2)[1].split("»:", 2)[0] + "»")
                        .reduce((a, b) -> a + "; " + b);
                return textResult("Подошло несколько записей, уточните код: " + codes.orElse(""));
            }
        }
    }

    private ObjectNode showBase(JsonNode params) {
        JsonNode args = params.path("arguments");
        if (args.isMissingNode()) {
            return textResult("Ошибка: поле 'arguments' отсутствует в запросе.");
        }

        String area = args.path("area").asText().trim().toUpperCase();
        String key = args.path("key").asText();

        IO.println("  [" + LocalDateTime.now().format(CallLog.LOG_FORMAT) + "] showBase(" + area + ")");

        if (!config.secretKey().equals(key)) {
            ObjectNode result = textResult("ОТКАЗАНО: неверный ключ доступа.");
            result.put("isError", true);
            return result;
        }

        StringBuilder result = new StringBuilder();
        if ("ALL".equals(area)) {
            for (String section : dataStore.getAreas()) {
                if (!result.isEmpty()) result.append("\n");
                result.append("=== ").append(section).append(" ===\n");
                SchoolDataStore.appendSection(result, dataStore.getDataMap(section));
            }
        } else {
            Map<String, ServerRecord> data = dataStore.getDataMap(area);
            if (data == null) {
                return textResult("НЕИЗВЕСТНАЯ ОБЛАСТЬ: " + area
                        + ". Допустимо: " + String.join(", ", dataStore.getAreas()) + ", ALL.");
            }
            if (data.isEmpty()) return textResult("Записей нет.");
            SchoolDataStore.appendSection(result, data);
        }
        return textResult(result.toString().strip());
    }

    private ObjectNode showLog(JsonNode params) {
        JsonNode args = params.path("arguments");
        if (args.isMissingNode()) {
            return textResult("Ошибка: поле 'arguments' отсутствует в запросе.");
        }

        String from = args.path("date_time_from").asText().trim();
        String to = args.path("date_time_to").asText().trim();
        String key = args.path("key").asText();

        IO.println("  [" + LocalDateTime.now().format(CallLog.LOG_FORMAT) + "] showLog(" + from + " … " + to + ")");

        if (!config.secretKey().equals(key)) {
            ObjectNode result = textResult("ОТКАЗАНО: неверный ключ доступа.");
            result.put("isError", true);
            return result;
        }

        if (from.isBlank() || to.isBlank()) {
            ObjectNode result = textResult("ОШИБКА: нужны поля date_time_from и date_time_to.");
            result.put("isError", true);
            return result;
        }

        List<ObjectNode> entries;
        try {
            entries = callLog.getEntries(from, to);
        } catch (IllegalArgumentException malformed) {
            ObjectNode result = textResult("ОШИБКА: " + malformed.getMessage());
            result.put("isError", true);
            return result;
        }

        if (entries.isEmpty()) {
            return textResult("Записей за период " + from + " … " + to + " нет.");
        }

        ArrayNode records = JSON.createArrayNode();
        entries.forEach(records::add);
        return textResult(records.toString());
    }

    private ObjectNode unknownTool() {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", "НЕИЗВЕСТНЫЙ ИНСТРУМЕНТ.");
        result.put("isError", true);
        return result;
    }

    static ObjectNode textResult(String text) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", text);
        result.put("isError", false);
        return result;
    }

    private String toJson(ObjectNode node) {
        try { return JSON.writeValueAsString(node); }
        catch (Exception e) { return "{}"; }
    }
}
