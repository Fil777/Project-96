/// FIL - Немного подправленный файл, некоторые вызовы были в устаревшем виде.
///
/// Свой MCP-сервер: инструменты школы, доступные любому агенту.
///
/// В третьем модуле инструменты жили внутри агента: метод с аннотацией, тот же
/// процесс, тот же язык. MCP (Model Context Protocol) выносит их наружу —
/// в отдельную программу, к которой может подключиться чужой агент.
///
/// A2A из прошлого модуля отвечал на вопрос «как агентам разговаривать».
/// MCP отвечает на другой: «как дать агенту инструменты, не переписывая его».
///
/// ⚠️ Программа общается по стандартному вводу-выводу, и печатать в stdout
/// нельзя ни строчки: там протокол. Всё служебное — в stderr.

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.McpJsonMapperSupplier;
import java.util.ServiceLoader;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;

static final Map<String, String> MODULES = Map.of(
        "M-01", "ОПУБЛИКОВАН — открыт студентам с 20 июля, записалось 312 человек.",
        "M-02", "СЦЕНАРИЙ ГОТОВ — запись назначена на четверг, монтаж не начат.",
        "M-03", "В РАБОТЕ — сценарий написан наполовину, тесты не составлены.");

static final Map<String, String> WEBINARS = Map.of(
        "W-07", "ЕСТЬ МЕСТА — свободно 12 из 50, начало 22 августа в 19:00.",
        "W-08", "МЕСТ НЕТ — набор закрыт, запись появится через три дня.");

/// Схема параметров — обычный JSON Schema. Её увидит модель на той стороне,
/// поэтому описания здесь так же важны, как текст аннотации @Tool.
// FIL - изменено
static Map<String, Object> schema(String field, String description) {
    return Map.of(
            "type", "object",
            "properties", Map.of(
                    field, Map.of("type", "string", "description", description)),
            "required", List.of(field));
}

/// Сериализатор транспорту нужен явно. SDK не создаёт его сам, но публикует
/// поставщика через механизм сервисов Java — берём оттуда, а не привязываемся
/// к конкретной библиотеке JSON.
static final McpJsonMapper MAPPER = ServiceLoader.load(McpJsonMapperSupplier.class)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("нет поставщика McpJsonMapper"))
        .get();

static McpServerFeatures.SyncToolSpecification tool(
        String name, String description, String field, String fieldDescription,
        Map<String, String> data, String notFound) {

    // изменено
    return McpServerFeatures.SyncToolSpecification.builder()
            .tool(McpSchema.Tool.builder(name, schema(field, fieldDescription))
                    .description(description)
                    .build())
            .callHandler((exchange, request) -> {
                String code = String.valueOf(request.arguments().get(field));
                // ⚠️ stderr, а не stdout: stdout занят протоколом.
                System.err.println("  [MCP] " + name + "(" + code + ")");
                return McpSchema.CallToolResult.builder()
                        .addTextContent(data.getOrDefault(code, notFound))
                        .build();
            })
            .build();
}

void main() {
    var server = McpServer.sync(new StdioServerTransportProvider(MAPPER))
            .serverInfo("school-tools", "1.0.0")
            .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
            .tools(List.of(
                    tool("moduleStatus",
                            "Возвращает состояние модуля курса по его коду.",
                            "moduleId", "Код модуля: «M-» и две цифры, например M-02",
                            MODULES, "НЕ НАЙДЕН — модуля с таким кодом нет в плане курса."),
                    tool("webinarSlots",
                            "Возвращает наличие мест и время вебинара по его коду.",
                            "webinarCode", "Код вебинара: «W-» и две цифры, например W-07",
                            WEBINARS, "НЕ НАЙДЕН — вебинара с таким кодом в расписании нет.")))
            .build();

    System.err.println("[MCP] сервер school-tools готов, инструментов: 2");

    // Сервер живёт, пока жив стандартный ввод: закроет его тот, кто запустил.
    try {
        Thread.currentThread().join();
    } catch (InterruptedException stop) {
        Thread.currentThread().interrupt();
    }
    server.close();
}
