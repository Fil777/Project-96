/// Клиент MCP: полный список инцидентов через fullBase.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

static final ObjectMapper JSON = new ObjectMapper();

static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

static final String MCP_URL = "http://localhost:8385/mcp";

// универсальный вызов: любой метод MCP, любые параметры
static JsonNode callMcp(String method, String paramsJson) throws Exception {
    String body = """
            {"jsonrpc":"2.0","id":1,"method":"%s","params":%s}
            """.formatted(method, paramsJson);

    HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(MCP_URL))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

    HttpResponse<String> response = HTTP.send(request,
            HttpResponse.BodyHandlers.ofString());
    return JSON.readTree(response.body());
}

// сборка текста из всех content-блоков ответа инструмента
static String toolText(JsonNode reply) {
    if (reply.has("error")) {
        throw new IllegalStateException(
                "Ошибка RPC: " + reply.path("error").path("message").asText());
    }
    JsonNode result = reply.path("result");
    if (result.path("isError").asBoolean()) {
        throw new IllegalStateException("Инструмент сообщил об ошибке.");
    }
    StringBuilder sb = new StringBuilder();
    for (JsonNode block : result.path("content")) {
        if ("text".equals(block.path("type").asText())) {
            if (!sb.isEmpty()) sb.append("\n");
            sb.append(block.path("text").asText());
        }
    }
    return sb.toString();
}

void main() throws Exception {
    IO.println("=== Полный список инцидентов ===");

    JsonNode reply = callMcp("tools/call", """
            {"name":"fullBase",
             "arguments":{"area":"ACCIDENTS","key":"qwert1234"}}
            """);
    String text = toolText(reply);

    // одна запись — одна строка списка: готово к индексации
    List<String> records = text.lines()
            .filter(line -> !line.isBlank())
            .toList();

    IO.println("Получено записей: " + records.size() + "\n");
    records.forEach(IO::println);
}
