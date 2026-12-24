package server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import server.tool.ToolRegistry;
import shared.AppConfig;
import server.CallLog;

/// Маршрутизация JSON-RPC запросов MCP-сервера.
public class McpRouter {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ToolRegistry toolRegistry;
    private final CallLog callLog;
    private final AppConfig config;

    public McpRouter(ToolRegistry toolRegistry, CallLog callLog, AppConfig config) {
        this.toolRegistry = toolRegistry;
        this.callLog = callLog;
        this.config = config;
    }

    public String route(String method, JsonNode params, JsonNode id) {
        switch (method) {
            case "initialize" -> {
                ObjectNode reply = JSON.createObjectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", id);
                ObjectNode result = reply.putObject("result");
                result.put("protocolVersion", "2026-12-15");
                result.putObject("capabilities").putObject("tools");
                ObjectNode info = result.putObject("serverInfo");
                info.put("name", "school-tools-http");
                info.put("version", "1.0.1");
                return toJson(reply);
            }
            case "tools/list" -> {
                ObjectNode reply = JSON.createObjectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", id);
                reply.set("result", toolRegistry.listTools());
                return toJson(reply);
            }
            case "tools/call" -> {
                String name = params.path("name").asText("");
                JsonNode args = params.path("arguments");
                String serviceDesc = describeService(name);
                callLog.record(serviceDesc, args.isMissingNode() ? JSON.createObjectNode() : args);
                IO.println("  [" + LocalDateTime.now().format(CallLog.LOG_FORMAT) + "] " + serviceDesc);

                ObjectNode reply = JSON.createObjectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", id);
                reply.set("result", toolRegistry.call(name, params));
                return toJson(reply);
            }
            default -> {
                ObjectNode reply = JSON.createObjectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", id);
                ObjectNode error = reply.putObject("error");
                error.put("code", -32601);
                error.put("message", "метод не поддерживается: " + method);
                return toJson(reply);
            }
        }
    }

    private String toJson(ObjectNode node) {
        try { return JSON.writeValueAsString(node); }
        catch (Exception e) { return "{}"; }
    }

    private String describeService(String name) {
        if ("semanticSearch".equals(name)) return "semanticSearch";
        return "tools/call " + name;
    }
}
