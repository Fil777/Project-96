package client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import shared.AppConfig;

/// Клиент для работы с MCP-сервером (Pr963).
public class McpReader {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AppConfig CONFIG = AppConfig.DEFAULT;
    private static final String SERVER_URL = "http://localhost:" + CONFIG.mcpPort() + "/mcp";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final AtomicInteger NEXT_ID = new AtomicInteger(100001);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT).build();

    void main() {
        boolean cycle = true;
        IO.println("Контролёр сервера инструментов школы");
        IO.println("MCP-сервер: " + SERVER_URL + "\n");
        printCommands();
        do {
            IO.print("> ");
            String line = IO.readln().strip();
            String[] parts = line.split("\\s+");
            String cmd = parts.length > 0 ? parts[0].toLowerCase() : "";
            switch (cmd) {
                case ""     -> printCommands();
                case "base" -> doBase(parts.length > 1 ? parts[1] : "ALL");
                case "log"  -> doLog(parts);
                case "exit" -> cycle = false;
                default     -> IO.println("Неизвестная команда: " + cmd);
            }
            IO.println();
        } while (cycle);
    }

    private void printCommands() {
        IO.println("Команды:");
        IO.println("  base <область>      — выгрузка базы (без параметра — всё)");
        IO.println("  log [с .. по]       — лог за период: ГГГГ-ММ-ДД ЧЧ:ММ");
        IO.println("  exit                — выход\n");
    }

    private void doBase(String area) {
        String answer = callTool("showBase", Map.of("area", area.toUpperCase(), "key", CONFIG.secretKey()));
        if (answer != null) IO.println(maskSecret(answer));
    }

    private void doLog(String[] parts) {
        String from, to;
        if (parts.length >= 5) {
            from = parts[1] + " " + parts[2];
            to = parts[3] + " " + parts[4];
            if (!isValidBound(from) || !isValidBound(to)) {
                IO.println("Формат: log ГГГГ-ММ-ДД ЧЧ:ММ ГГГГ-ММ-ДД ЧЧ:ММ");
                return;
            }
        } else {
            LocalDate today = LocalDate.now();
            IO.print(" с [" + today + " 00:00]: ");
            String a = IO.readln().strip();
            from = a.isBlank() ? today + " 00:00" : a;
            IO.print("по [" + today + " 23:59]: ");
            a = IO.readln().strip();
            to = a.isBlank() ? today + " 23:59" : a;
            if (!isValidBound(from) || !isValidBound(to)) {
                IO.println("Неверный формат даты");
                return;
            }
        }

        String answer = callTool("showLog", Map.of(
                "date_time_from", from, "date_time_to", to, "key", CONFIG.secretKey()));
        if (answer == null) return;

        try {
            JsonNode parsed = JSON.readTree(answer);
            if (!parsed.isArray()) { IO.println(answer); return; }
            IO.println("Лог с " + from + " по " + to + ", записей: " + parsed.size() + "\n");
            System.out.printf("%-25s %-30s %s%n", "ВРЕМЯ", "СЕРВИС", "ПАРАМЕТРЫ");
            System.out.printf("%-25s %-30s %s%n", "-".repeat(23), "-".repeat(28), "-".repeat(40));
            for (JsonNode record : parsed) {
                String time = record.hasNonNull("time") ? record.path("time").asText() : "?";
                String service = record.hasNonNull("service") ? record.path("service").asText() : "?";
                String params = record.hasNonNull("params") ? maskSecret(record.path("params").toString()) : "{}";
                System.out.printf("%-25s %-30s %s%n", time, service, params);
            }
        } catch (Exception e) {
            IO.println(answer);
        }
    }

    private String maskSecret(String text) {
        String key = CONFIG.secretKey();
        if (key == null || key.isEmpty() || text == null) return text;
        return text.replace(key, "***");
    }

    private boolean isValidBound(String bound) {
        return bound.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")
                && bound.compareTo("2000-01-01 00:00") >= 0
                && bound.compareTo("2099-12-31 23:59") <= 0;
    }

    private String callTool(String name, Map<String, Object> args) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", name);
            params.put("arguments", args);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("id", NEXT_ID.getAndIncrement());
            body.put("method", "tools/call");
            body.put("params", params);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(SERVER_URL))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                IO.println("Ошибка " + response.statusCode());
                return null;
            }

            JsonNode reply = JSON.readTree(response.body());
            if (reply.has("error")) {
                IO.println("Сервер ответил ошибкой: " + reply.path("error").path("message").asText());
                return null;
            }

            JsonNode content = reply.path("result").path("content");
            if (!content.isArray() || content.isEmpty()) {
                IO.println("Сервер вернул пустой ответ");
                return null;
            }
            return content.get(0).path("text").asText();
        } catch (Exception e) {
            IO.println("Нет связи с сервером: " + e.getMessage());
            IO.println("Запустите сервер: ./gradlew pr961");
            return null;
        }
    }
}
