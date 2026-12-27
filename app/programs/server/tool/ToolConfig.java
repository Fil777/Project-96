package server.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/// Конфигурация инструментов MCP-сервера, загружаемая из JSON-файла.
public class ToolConfig {

    private static final ObjectMapper JSON = new ObjectMapper();

    /// Одна запись конфигурации инструмента.
    public record ToolEntry(String service, String idName, String area,
                            String label, String description, String idDescription, String missing,
                            String access) {}

    private final List<ToolEntry> tools = new ArrayList<>();
    private final Map<String, ToolEntry> byArea = new LinkedHashMap<>();

    /// Загружает конфигурацию из JSON-файла.
    public static ToolConfig load(Path file) throws IOException {
        if (!Files.exists(file)) {
            throw new IllegalStateException("файл конфигурации не найден: " + file.toAbsolutePath());
        }

        String content = Files.readString(file);
        return parse(content);
    }

    /// Парсит JSON-строку в конфигурацию.
    public static ToolConfig parse(String json) throws IOException {
        ToolConfig config = new ToolConfig();
        JsonNode root = JSON.readTree(json);

        for (JsonNode item : root) {
            String service = required(item, "service");
            String idName = required(item, "idName");
            String area = required(item, "area");
            String label = item.has("label") && !item.get("label").asText("").isBlank()
                    ? item.get("label").asText()
                    : area.toLowerCase() + "ов";
            String description = required(item, "description");
            String idDescription = required(item, "idDescription");
            String missing = required(item, "missing");
            String access = item.has("access") && !item.get("access").asText("").isBlank()
                    ? item.get("access").asText()
                    : "конфиденциальный";

            ToolEntry entry = new ToolEntry(service, idName, area, label, description, idDescription, missing, access);
            config.tools.add(entry);
            config.byArea.put(area, entry);
        }

        return config;
    }

    /// Возвращает список всех инструментов.
    public List<ToolEntry> tools() {
        return List.copyOf(tools);
    }

    /// Возвращает уникальные области данных (без SEARCH).
    public List<String> dataAreas() {
        return byArea.keySet().stream()
                .filter(a -> !"SEARCH".equals(a))
                .toList();
    }

    /// Возвращает метки областей: область -> label.
    public Map<String, String> areaLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        for (ToolEntry entry : tools) {
            labels.put(entry.area(), entry.label());
        }
        return Map.copyOf(labels);
    }

    /// Возвращает уровни доступа областей: область -> access.
    public Map<String, String> areaAccess() {
        Map<String, String> access = new LinkedHashMap<>();
        for (ToolEntry entry : tools) {
            access.put(entry.area(), entry.access());
        }
        return Map.copyOf(access);
    }

    /// Возвращает запись инструмента по имени.
    public ToolEntry getTool(String name) {
        return tools.stream()
                .filter(t -> t.service().equals(name))
                .findFirst()
                .orElse(null);
    }

    /// Возвращает запись по области.
    public ToolEntry getByArea(String area) {
        return byArea.get(area);
    }

    /// Возвращает публичные инструменты — показываются в списке, выполняются без подтверждения.
    public Set<String> publicTools() {
        return tools.stream()
                .filter(t -> "публичный".equals(t.access))
                .map(ToolEntry::service)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Возвращает конфиденциальные инструменты — показываются в списке, требуют подтверждения.
    public Set<String> confidentialTools() {
        return tools.stream()
                .filter(t -> "конфиденциальный".equals(t.access))
                .map(ToolEntry::service)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Возвращает закрытые инструменты — не показываются в списке, запросы не обрабатываются.
    public Set<String> closedTools() {
        return tools.stream()
                .filter(t -> "закрытый".equals(t.access))
                .map(ToolEntry::service)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Есть ли инструмент с таким именем.
    public boolean hasTool(String name) {
        return tools.stream().anyMatch(t -> t.service().equals(name));
    }

    private static String required(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.asText("").isBlank()) {
            throw new IllegalStateException("отсутствует поле '" + field + "' в конфигурации");
        }
        return value.asText();
    }
}
