package agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import server.tool.ToolConfig;

/// HTTP-агент с инструментами MCP-сервера (2).
public class HttpAgent {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final shared.AppConfig CONFIG = shared.AppConfig.DEFAULT;

    void main() throws Exception {
        McpClient mcp;
        try {
            mcp = DefaultMcpClient.builder()
                    .transport(StreamableHttpMcpTransport.builder().url(CONFIG.mcpUrl()).build())
                    .build();
            IO.println("\nMCP-сервер: " + CONFIG.mcpUrl());
            IO.println("  Инструменты:");
            mcp.listTools().forEach(tool -> {
                if (!Set.of("showBase", "showLog").contains(tool.name()))
                    IO.println("      " + String.format("%-14s", tool.name()) + " — " + tool.description());
            });
        } catch (Exception e) {
            IO.println("MCP-сервер недоступен: " + CONFIG.mcpUrl());
            IO.println("  причина: " + shared.RagEngine.rootCause(e));
            IO.println("  запустите: ./gradlew 1");
            return;
        }

        // Загружаем конфигурацию инструментов для AccessControl
        Set<String> publicTools;
        Set<String> confidentialTools;
        Set<String> closedTools;
        try {
            Path configPath = findConfigFile();
            if (configPath != null) {
                ToolConfig toolConfig = ToolConfig.load(configPath);
                publicTools = toolConfig.publicTools();
                confidentialTools = toolConfig.confidentialTools();
                closedTools = toolConfig.closedTools();
                IO.println("  Конфигурация доступа: " + publicTools.size() + " публичных, " + confidentialTools.size() + " конфиденциальных, " + closedTools.size() + " закрытых");
            } else {
                publicTools = Set.of();
                confidentialTools = Set.of();
                closedTools = Set.of();
                IO.println("  Конфигурация доступа: файлы не найдены, используются значения по умолчанию");
            }
        } catch (Exception e) {
            IO.println("  Ошибка загрузки конфигурации доступа: " + e.getMessage());
            publicTools = Set.of();
            confidentialTools = Set.of();
            closedTools = Set.of();
        }

        agent.control.AccessControl accessControl = new agent.control.AccessControl(publicTools, confidentialTools, closedTools);
        agent.control.ApprovalGate approvalGate = new agent.control.ApprovalGate();
        agent.control.ModelGuard modelGuard = new agent.control.ModelGuard();
        Map<String, List<String>> factsByStudent = new ConcurrentHashMap<>();
        Set<String> activeIds = ConcurrentHashMap.newKeySet();

        ChatModel strictModel = OllamaChatModel.builder()
                .baseUrl(CONFIG.baseUrl()).modelName(CONFIG.model())
                .timeout(CONFIG.modelTimeout()).numCtx(CONFIG.contextBuffer())
                .responseFormat(ResponseFormat.JSON).build();

        FactExtractor extractorService = AiServices.builder(FactExtractor.class)
                .chatModel(strictModel).build();

        ChatModel model = OllamaChatModel.builder()
                .baseUrl(CONFIG.baseUrl()).modelName(CONFIG.model())
                .timeout(CONFIG.modelTimeout()).numCtx(CONFIG.contextBuffer()).build();

        WebDesk desk = buildAgent(
                modelGuard.guardInOut(CONFIG, model),
                factsByStudent,
                accessControl,
                approvalGate,
                null,
                extractorService,
                mcp
        );

        var server = HttpServer.create(new InetSocketAddress(CONFIG.agentPort()), 0);
        server.createContext("/api/chat", ex -> handleChat(ex, desk, extractorService, factsByStudent, activeIds, mcp));
        server.createContext("/api/delete/", ex -> handleDeleteInfo(ex, activeIds));
        server.createContext("/api/info/", ex -> handleGetInfo(ex));
        server.createContext("/api/approvals", ex -> handleApprovalsGet(ex, approvalGate));
        server.createContext("/api/approval", ex -> handleApprovalPost(ex, approvalGate));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        IO.println("\nАктивирована модель OLLAMA " + CONFIG.model());
        IO.println("Дежурный слушает http://localhost:" + CONFIG.agentPort() + "/api/chat");
        IO.println("Остановить — Ctrl+C\n");
    }

    private static Path findConfigFile() throws Exception {
        String userDir = System.getProperty("user.dir");
        String[] candidates = {
            "programs/data/pr961-server-areas.json",
            "../programs/data/pr961-server-areas.json",
            "data/pr961-server-areas.json"
        };
        for (String c : candidates) {
            Path p = Path.of(userDir, c);
            if (Files.exists(p)) return p;
        }
        return null;
    }

    private List<String> getBase(McpClient mcp) {
        try {
            var request = ToolExecutionRequest.builder()
                    .name("showBase")
                    .arguments(JSON.writeValueAsString(Map.of("area", "ALL", "key", CONFIG.secretKey())))
                    .build();
            String text = mcp.executeTool(request).resultText();
            return text.lines().filter(l -> !l.isBlank()).filter(l -> !l.startsWith("===")).toList();
        } catch (Exception e) {
            IO.println("  Не удалось выгрузить базу: " + shared.RagEngine.rootCause(e));
            return List.of();
        }
    }

    private String requestStudentName(McpClient mcp, String studentId) {
        try {
            var request = ToolExecutionRequest.builder()
                    .name("userInfo")
                    .arguments(JSON.writeValueAsString(Map.of("userId", studentId)))
                    .build();
            String text = mcp.executeTool(request).resultText();
            var matcher = java.util.regex.Pattern.compile("^" + studentId + " «([^»]+)»")
                    .matcher(text.strip());
            return matcher.find() ? matcher.group(1).trim() : "";
        } catch (Exception e) {
            StudentIdUtils.print("  [ошибка userInfo] " + shared.RagEngine.rootCause(e), CONFIG);
            return "";
        }
    }

    private WebDesk buildAgent(ChatModel model, Map<String, List<String>> factsByStudent,
                               agent.control.AccessControl accessControl, agent.control.ApprovalGate approvalGate,
                               shared.RagEngine ragEngine, FactExtractor extractorService,
                               McpClient mcp) {
        ToolProvider guarded = request -> {
            ToolProviderResult original = McpToolProvider.builder().mcpClients(mcp).build().provideTools(request);
            ToolProviderResult.Builder result = ToolProviderResult.builder();
            original.aiServiceTools().forEach(tool ->
                    result.add(tool.toolSpecification(),
                            (req, memoryId) -> new agent.control.ToolGuard(tool.toolExecutor(),
                                    approvalGate, accessControl, String.valueOf(memoryId),
                                    tool.toolSpecification().name()).execute(req.arguments())));
            return result.build();
        };

        return AiServices.builder(WebDesk.class)
                .chatModel(model)
                .systemMessageProvider(memoryId -> {
                    String sid = (String) memoryId;
                    List<String> facts = factsByStudent.getOrDefault(sid, List.of());
                    return AgentConfig.systemInstructions(facts);
                })
                .chatMemoryProvider(dialogId -> MessageWindowChatMemory.builder()
                        .id(dialogId).maxMessages(20).chatMemoryStore(new agent.storage.DialogArchive()).build())
                .toolProvider(guarded)
                .build();
    }

    private void handleChat(HttpExchange exchange, WebDesk desk,
                            FactExtractor extractorService,
                            Map<String, List<String>> factsByStudent,
                            Set<String> activeIds, McpClient mcp) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, wrapError("нужен POST"));
            return;
        }
        ChatRequest request;
        try { request = JSON.readValue(exchange.getRequestBody(), ChatRequest.class); }
        catch (IOException e) { respond(exchange, 400, wrapError("некорректный JSON")); return; }

        String studentId = StudentIdUtils.extract(request.studentId() != null ? request.studentId() : "");
        if (studentId.isBlank()) { respond(exchange, 400, wrapError("Нужен 6-значный studentId")); return; }
        if (!activeIds.add(studentId)) { respond(exchange, 400, wrapError("Студент уже работает")); return; }

        try {
            String message = request.message();
            String studentName = requestStudentName(mcp, studentId);
            if (!studentName.isBlank()) {
                StudentIdUtils.print("  [лицо  ] Студент " + studentId + ": " + studentName, CONFIG);
            }
            message = "Номер студенческого билета: " + studentId
                    + (studentName.isBlank() ? "" : ". Имя: " + studentName) + ". " + message;
            StudentIdUtils.print("  [запрос] " + message, CONFIG);

            List<String> newFacts = new ArrayList<>(extractorService.extract(message).facts());
            agent.storage.FactsStore.Result loaded = agent.storage.FactsStore.load(studentId);
            if (!loaded.ok()) { activeIds.remove(studentId); respond(exchange, 500, wrapError(loaded.error())); return; }
            newFacts.addAll(loaded.facts());
            newFacts.add("Имя студента: " + studentName);
            List<String> finalFacts = StudentIdUtils.deduplicate(newFacts);
            factsByStudent.put(studentId, new ArrayList<>(finalFacts));

            agent.storage.FactsStore.Result saved = agent.storage.FactsStore.save(studentId, factsByStudent.get(studentId));
            if (!saved.ok()) { activeIds.remove(studentId); respond(exchange, 500, wrapError(saved.error())); return; }

            String ragSuggestion = "";
            ChatReply answer = new ChatReply(desk.ask(studentId, message + ragSuggestion));
            StudentIdUtils.print("  [ответ ] " + answer.reply(), CONFIG);
            respond(exchange, 200, JSON.writeValueAsString(answer));
        } catch (Exception e) {
            StudentIdUtils.print("  [ошибка] " + e.getMessage(), CONFIG);
            e.printStackTrace();
            try {
                respond(exchange, 500, wrapError("Ошибка обработки: " + e.getMessage()));
            } catch (IOException ex) {
                IO.println("Не удалось отправить ответ об ошибке: " + ex.getMessage());
            }
        } finally {
            activeIds.remove(studentId);
        }
    }

    private void handleGetInfo(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, wrapError("нужен GET")); return;
        }
        String studentId = StudentIdUtils.extract(exchange.getRequestURI().getPath().trim());
        if (studentId.isEmpty()) { respond(exchange, 400, wrapError("Ожидается: /api/info/nnnnnn")); return; }

        String answer;
        if (agent.storage.FactsStore.exists(studentId)) {
            agent.storage.FactsStore.Result loaded = agent.storage.FactsStore.load(studentId);
            answer = "Факты: " + String.join(". ", loaded.facts()) + ". ";
        } else {
            answer = "Фактов о " + studentId + " не обнаружено. ";
        }
        if (agent.storage.DialogArchive.exists(studentId)) {
            answer += "Переписка (" + agent.storage.DialogArchive.count(studentId) + " сообщений).";
        } else {
            answer += "Переписка отсутствует.";
        }
        StudentIdUtils.print("  [информация] " + answer, CONFIG);
        respond(exchange, 200, wrapAnswer(answer));
    }

    private void handleDeleteInfo(HttpExchange exchange, Set<String> activeIds) throws IOException {
        if (!"DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, wrapError("нужен DELETE")); return;
        }
        String studentId = StudentIdUtils.extract(exchange.getRequestURI().getPath().trim());
        if (studentId.isEmpty()) { respond(exchange, 400, wrapError("Ожидается: /api/delete/nnnnnn")); return; }
        if (!activeIds.add(studentId)) { respond(exchange, 400, wrapError("Студент уже работает")); return; }
        try {
            var da = new agent.storage.DialogArchive();
            if (agent.storage.DialogArchive.exists(studentId)) da.deleteMessages(studentId);
            if (agent.storage.FactsStore.exists(studentId)) agent.storage.FactsStore.delete(studentId);
            StudentIdUtils.print("  [удаление] Данные " + studentId + " удалены", CONFIG);
            respond(exchange, 200, wrapAnswer("Данные студента " + studentId + " удалены."));
        } finally { activeIds.remove(studentId); }
    }

    private void handleApprovalsGet(HttpExchange exchange, agent.control.ApprovalGate approvalGate) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, wrapError("нужен GET")); return;
        }
        respond(exchange, 200, JSON.writeValueAsString(approvalGate.listPending()));
    }

    private void handleApprovalPost(HttpExchange exchange, agent.control.ApprovalGate approvalGate) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, wrapError("нужен POST")); return;
        }
        DecisionRequest decision;
        try { decision = JSON.readValue(exchange.getRequestBody(), DecisionRequest.class); }
        catch (IOException e) { respond(exchange, 400, wrapError("некорректный JSON")); return; }
        if (decision.id() == null || decision.id().isBlank() || decision.approved() == null) {
            respond(exchange, 400, wrapError("нужны id и approved")); return;
        }
        boolean delivered = approvalGate.decide(decision.id(), decision.approved());
        respond(exchange, delivered ? 200 : 404, wrapAnswer(delivered ? "решение принято" : "заявка не найдена"));
    }

    private void respond(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }

    private String wrapAnswer(String text) {
        try { return JSON.writeValueAsString(Map.of("reply", text)); }
        catch (Exception e) { return "{\"reply\":\"Ошибка\"}"; }
    }

    private String wrapError(String text) {
        try { return JSON.writeValueAsString(Map.of("error", text)); }
        catch (Exception e) { return "{\"error\":\"Ошибка\"}"; }
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
record DecisionRequest(String id, Boolean approved) {}
