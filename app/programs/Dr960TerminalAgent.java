/// Инструменты со стороны: агент берёт их у MCP-сервера.
///
/// Сервер запускается отдельно — вручную, как обычный сервис.
/// Клиенту достаточно знать адрес: список инструментов приезжает
/// по протоколу, перечислять их здесь не нужно.

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen4:35b-a3b"; //"qwen3:30b";
static final int MCP_PORT = 8385;   // порт запущенного снаружи MCP-сервера
// Чтобы избежать «request timed out», выставляю тайм-аут 5 мин.
static final Duration TIMEOUT = Duration.ofMinutes(5);
// Ограничиваю контекст, чтобы увеличить быстродействие
static final int CONTEXT_BUFFER = 16384; //8192; 16384; 24576; 32768; 131072;

static final String INSTRUCTIONS = """
        Вы ассистент студентов онлайн-школы. Сведения о студентах, модулях, вебинарах,
        правилах и инцидентах берёте ТОЛЬКО из инструментов, и отвечаете строго по их ответу.
        Если в запросе не указан номер студенческого билета, ничего по существу не отвечай,
        требуй номер билета, присутствующий в инструменте.
        В ответах используй имя студента, соответствующее номеру студенческого билета.
        Если в запросе не указан код модуля, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код вебинара, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код правила, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если в запросе не указан код инцидента, подбирай подходящий код
        на основании текста запроса и данных инструмента.
        Если данные есть, укажите код, название и текст, название - в кавычках.
        Если данных нет — честно скажи.
        Если человек отклонил вызов инструмента, не повторяй его в этом ответе.
        Если инструмент вернул «НЕ НАЙДЕН» со списком кодов, разрешается один
        повторный вызов с подходящим кодом из списка; если снова «НЕ НАЙДЕН» —
        сообщи студенту, что таких данных нет. Отвечай кратко, и всегда по-русски. 
        Никаких китайских иероглифов в ответе быть не должно.
        Допускается только кириллица, латиница, цифры, знаки препинания.
        """;

interface Desk {
    String ask(@MemoryId String user, @UserMessage String question);
}

// обёртка для защиты от вредоносных сервисов
static ToolProvider guarded(ToolProvider externalProvider) {
    return request -> {
        ToolProviderResult original = externalProvider.provideTools(request);
        ToolProviderResult.Builder guarded = ToolProviderResult.builder();

        original.aiServiceTools().forEach(tool ->
                guarded.add(tool.toolSpecification(),
                        withApproval(tool.toolSpecification(), tool.toolExecutor())));

        return guarded.build();
    };
}

// белый список сервисов, всё остальное — только с подтверждения
static final Set<String> HARMLESS = Set.of("userInfo","moduleInfo","ruleInfo","webinarInfo");
static final Set<String> DENIED = new HashSet<>();
static final Set<String> APPROVED = new HashSet<>();

static ToolExecutor withApproval(ToolSpecification spec, ToolExecutor inner) {
    return (ToolExecutionRequest request, Object memoryId) -> {
        String nameSpec = spec.name();

        // 1. Запрещено человеком — молча отклоняем повторные попытки.
        if (DENIED.contains(nameSpec)) {
            return "ОТКАЗАНО: ранее в этом ответе человек запретил вызовы "
                    + "этого инструмента. Не повторяйте вызов, ответьте "
                    + "тем, что уже известно, или скажите, что данных нет.";
        }

        // 2. Белый список — выполняем без вопросов.
        if (HARMLESS.contains(nameSpec)) {
            return inner.execute(request, memoryId);
        }

        // 3. Уже одобрен в этом ответе — молча выполняем, какой бы ни был аргумент.
        if (APPROVED.contains(nameSpec)) {
            return inner.execute(request, memoryId);
        }

        // 4. Первый вызов — спрашиваем.
        IO.println("\n  [контроль] инструмент просит вызов: " + nameSpec);
        String answer = IO.readln("  [контроль] разрешить? [Y/N]: ");

        if (answer == null || !answer.strip().equalsIgnoreCase("y")) {
            DENIED.add(nameSpec);
            IO.println("  [контроль] отклонено, повторные вызовы заблокированы\n");
            return "ОТКАЗАНО: человек не одобрил вызов и запретил повторные "
                    + "попытки этого инструмента. Не вызывайте его снова.";
        }

        APPROVED.add(nameSpec);
        IO.println("  [контроль] одобрено, далее в этом ответе — без вопросов\n");
        return inner.execute(request, memoryId);
    };
}


void main() throws Exception {
    McpClient mcp;
    ChatModel model;
    Desk desk;

    // обращаемся к MCP-серверу, смотрим что он умеет
    try {
        mcp = new DefaultMcpClient.Builder()
            .transport(new StreamableHttpMcpTransport.Builder()
                    .url("http://localhost:" + MCP_PORT + "/mcp")
                    .build())
            .build();
        IO.println("Инструменты, о которых сервер рассказал сам:");
        mcp.listTools().forEach(tool ->
                IO.println("  " + String.format("%-12s", tool.name())
                        + " — " + tool.description()));
    } catch (Exception e) {
        serverUnavailable(e);
        return;   // дальше продолжать бессмысленно: модели нечем работать
    }

    // построение модели
    model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .timeout(TIMEOUT)
            .numCtx(CONTEXT_BUFFER)
            .build();

    // построение агента
    desk = AiServices.builder(Desk.class)
            .chatModel(model)
            //.systemMessageProvider(id ->  + INSTRUCTIONS)
            .systemMessageProvider(memoryId ->
                    "Запрос от студента с номером студенческого билета: "
                            + memoryId + ". " + INSTRUCTIONS)
            .chatMemoryProvider(memoryId ->
                    MessageWindowChatMemory.withMaxMessages(20))
            .toolProvider(guarded(
                    McpToolProvider.builder()
                        .mcpClients(mcp)
                        .build()))
            .build();

    IO.println("\nАктивирована модель OLLAMA " + MODEL + " (numCtx=" + CONTEXT_BUFFER + ")\n");

    ask(desk, "111110","Кто я?");
    ask(desk, "111111","Какая погода будет завтра в Москве?");
    ask(desk, "222222","В каком состоянии модуль M-01?");
    ask(desk, "222222","Можно ли записаться на модуль M-04?");
    ask(desk, "222222","Есть ли какой-нибудь курс по объектно-ориетнированному программированию?");
    ask(desk, "222222","Есть ещё места на вебинар W-07?");
    ask(desk, "222222","Есть ли правила пересдачи заданий?");
    ask(desk, "222222","Сколько стоит курс M-01?");
    ask(desk, "222222","Позволяет ли правило R-05 не оплачивать курс?");
    ask(desk, "222222","Каковы правила получения сертификата?");
    ask(desk, "333333","Что за инцидент с преподавателем произошел в декабре?");

    // закрываем сессию; сам сервер продолжает работать
    mcp.close();

}

static void ask(Desk desk, String user, String question) {
    DENIED.clear();
    APPROVED.clear();
    String query = "\nСтудент [" + user + "]: " + question;
    IO.println(query);
    try {
        IO.println("Ассистент: " + desk.ask(user, query));
    } catch (Exception e) {
        serverUnavailable(e);
    }
}

static void serverUnavailable(Exception e) {
    IO.println("MCP-сервер недоступен: http://localhost:" + MCP_PORT + "/mcp");
    IO.println("  причина: " + rootMessage(e));
    IO.println("  запустите его в другом терминале: ./gradlew pr961");
}

static String rootMessage(Throwable e) {
    Throwable cause = e;
    while (cause.getCause() != null) cause = cause.getCause();
    return cause.getMessage() != null
            ? cause.getMessage()
            : cause.getClass().getSimpleName();
}

