package server;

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

import shared.AppConfig;
import shared.DataPath;
import shared.RagEngine;
import server.data.SchoolDataStore;
import server.tool.ToolRegistry;

/// Точка входа MCP-сервера инструментов школы (Pr961).
public class McpServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    public void main() throws Exception {
        AppConfig config = AppConfig.DEFAULT;

        List<String> areas = List.of("USERS", "MODULES", "WEBINARS", "RULES", "ACCIDENTS");
        Map<String, String> areaLabels = Map.of(
                "USERS", "пользователей", "MODULES", "модулей",
                "WEBINARS", "вебинаров", "RULES", "правил", "ACCIDENTS", "инцидентов");

        SchoolDataStore dataStore = new SchoolDataStore(areas, areaLabels);
        dataStore.loadData(DataPath.dataFile(McpServer.class, "pr961-server-data.json"));

        CallLog callLog = new CallLog();
        RagEngine ragEngine = RagEngine.init(config, engine -> {});
        ToolRegistry toolRegistry = new ToolRegistry(dataStore, ragEngine, config, callLog);
        McpRouter router = new McpRouter(toolRegistry, callLog, config);

        var server = HttpServer.create(new InetSocketAddress(config.mcpPort()), 0);
        final McpRouter finalRouter = router;
        server.createContext("/mcp", exchange -> {
            try { handleMcp(exchange, finalRouter); }
            catch (IOException e) { IO.println("Ошибка: " + e.getMessage()); }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        IO.println("Инструменты школы слушают http://localhost:" + config.mcpPort() + "/mcp");
        IO.println("\nОстановить — Ctrl+C\n");
    }

    private void handleMcp(HttpExchange exchange, McpRouter router) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        String method = request.path("method").asText("");
        JsonNode id = request.path("id");

        if ("ping".equals(method)) {
            ObjectNode reply = JSON.createObjectNode();
            reply.put("jsonrpc", "2.0");
            reply.set("id", id);
            reply.putObject("result");
            respond(exchange, JSON.writeValueAsString(reply));
            return;
        }

        String response = router.route(method, request.path("params"), id);
        if (response != null) {
            respond(exchange, response);
        } else {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        }
    }

    private void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
