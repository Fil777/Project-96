package server.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import server.data.*;
import shared.*;
import server.CallLog;
import server.tool.ToolConfig;

/// Реестр инструментов MCP-сервера.
public class ToolRegistry {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, ToolSpec> byName = new LinkedHashMap<>();
    private final SchoolDataStore dataStore;
    private final RagEngine ragEngine;
    private final AppConfig config;
    private final CallLog callLog;
    private final ToolConfig toolConfig;

    public ToolRegistry(SchoolDataStore dataStore, RagEngine ragEngine, AppConfig config, CallLog callLog, ToolConfig toolConfig) {
        this.dataStore = dataStore;
        this.ragEngine = ragEngine;
        this.config = config;
        this.callLog = callLog;
        this.toolConfig = toolConfig;
        registerFromConfig();
    }

    private void registerFromConfig() {
        for (ToolConfig.ToolEntry entry : toolConfig.tools()) {
            // showBase и showLog обрабатываются отдельно, не регистрируем
            if ("showBase".equals(entry.service()) || "showLog".equals(entry.service())) continue;
            register(entry.service(), entry.idName(), entry.area(),
                    entry.description(), entry.idDescription(), entry.missing());
        }
    }

    private void register(String name, String field, String area,
                          String description, String fieldDescription, String missing) {
        byName.put(name, new ToolSpec(name, field, area, description, fieldDescription, missing));
    }

    public ObjectNode listTools() {
        ObjectNode result = JSON.createObjectNode();
        var tools = result.putArray("tools");

        // Не показываем закрытые инструменты
        Set<String> closed = toolConfig.closedTools();

        for (ToolSpec spec : byName.values()) {
            if (closed.contains(spec.name())) continue;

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
            Map<String, String> accessMap = toolConfig.areaAccess();
            for (String section : dataStore.getAreas()) {
                if (!result.isEmpty()) result.append("\n");
                String access = accessMap.getOrDefault(section, "конфиденциальный");
                result.append("=== ").append(section).append(" (").append(access).append(") ===\n");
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
