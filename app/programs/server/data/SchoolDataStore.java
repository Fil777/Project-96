package server.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/// Хранилище данных школы: область → (код → запись).
public class SchoolDataStore {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Map<String, ServerRecord>> base;
    private final List<String> areas;
    private final Map<String, String> areaLabels;

    public SchoolDataStore(List<String> areas, Map<String, String> areaLabels) {
        this.areas = areas;
        this.areaLabels = areaLabels;
        this.base = new LinkedHashMap<>();
        areas.forEach(area -> base.put(area, new LinkedHashMap<>()));
    }

    public Map<String, ServerRecord> getDataMap(String area) {
        return base.get(area);
    }

    public Map<String, Map<String, ServerRecord>> getAll() {
        return base;
    }

    public List<String> getAreas() {
        return areas;
    }

    public Map<String, String> getAreaLabels() {
        return areaLabels;
    }

    /// Загрузка данных из JSON-файла.
    public void loadData(Path file) throws IOException {
        IO.println("Загрузка данных из файла");

        if (!Files.exists(file)) {
            throw new IllegalStateException("файл данных не найден: "
                    + file.toAbsolutePath()
                    + " (текущая папка: " + Path.of("").toAbsolutePath() + ")");
        }

        JsonNode root = JSON.readTree(Files.readString(file));

        for (JsonNode item : root) {
            String area = required(item, "area");
            String code = required(item, "code");
            String title = required(item, "title");
            String text = required(item, "text");

            Map<String, ServerRecord> target = base.get(area);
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

        IO.println("Загружено записей: "
                + areas.stream()
                .map(area -> base.get(area).size() + " " + areaLabels.get(area))
                .collect(Collectors.joining(", "))
                + '\n');
    }

    /// Вывод всех записей одной области в StringBuilder.
    public static void appendSection(StringBuilder sb, Map<String, ServerRecord> data) {
        data.forEach((code, record) ->
                sb.append(code).append(" «").append(record.title())
                        .append("»: ").append(record.text()).append("\n"));
    }

    private static String required(JsonNode item, String field) {
        JsonNode value = item.path(field);
        if (value.isMissingNode() || value.asText("").isBlank()) {
            throw new IllegalStateException("в записи отсутствует или пусто поле '"
                    + field + "'");
        }
        return value.asText();
    }
}
