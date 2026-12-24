package server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/// Журнал обращений к MCP-серверу.
public class CallLog {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final DateTimeFormatter LOG_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss:SSSS")
                    .withZone(ZoneId.systemDefault());

    private final NavigableMap<String, String> calls = new ConcurrentSkipListMap<>();

    public synchronized void record(String service, JsonNode params) {
        ObjectNode entry = JSON.createObjectNode();
        entry.put("service", service);
        entry.set("params", params);
        String value = entry.toString();

        String key = LocalDateTime.now().format(LOG_FORMAT);
        while (calls.containsKey(key)) {
            int fraction = Integer.parseInt(key.substring(key.length() - 4)) + 1;
            key = key.substring(0, key.length() - 4) + String.format("%04d", fraction);
        }
        calls.put(key, value);
    }

    public List<ObjectNode> getEntries(String from, String to) {
        if (!from.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")
                || !to.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")) {
            throw new IllegalArgumentException("границы времени должны быть в формате \"yyyy-MM-dd HH:mm\"");
        }

        List<ObjectNode> entries = new ArrayList<>();
        calls.subMap(from, true, to + ":59:9999", true).forEach((key, value) -> {
            try {
                ObjectNode entry = (ObjectNode) JSON.readTree(value);
                entry.put("time", key);
                entries.add(entry);
            } catch (Exception broken) { /* skip */ }
        });
        return entries;
    }
}
