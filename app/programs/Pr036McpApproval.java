/// Чужое под контролем: одобрение человеком для инструментов со стороны.
///
/// Чужой сервер — это чужой код, который что-то делает на вашей машине
/// или от вашего имени. Списка его инструментов вы заранее не знаете:
/// он приезжает по протоколу и может измениться после обновления сервера.
///
/// Приём тот же, что в уроке про человека в контуре: декоратор вокруг
/// исполнителя. Разница в том, что оборачивать приходится не свой метод,
/// а каждый инструмент из приехавшего списка.

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import java.util.List;
import java.util.Set;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";

/// Что разрешено без вопросов. Всё остальное — только с одобрения.
static final Set<String> HARMLESS = Set.of("get_current_time");

static final String INSTRUCTIONS = """
        Вы дежурный онлайн-школы. Вебинары идут по московскому времени.
        Время в других часовых поясах берёте ТОЛЬКО из инструментов.
        Если инструмент отказал — скажите об этом прямо, не выдумывая ответ.
        Кратко и всегда по-русски.""";

interface Desk {
    String ask(String question);
}

/// Оборачивает каждый инструмент чужого сервера. Список приходит снаружи,
/// поэтому обходим его целиком, а не перечисляем имена руками.
// FIL - изменено
static ToolProvider guarded(ToolProvider inner) {
    return request -> {
        ToolProviderResult original = inner.provideTools(request);
        ToolProviderResult.Builder guarded = ToolProviderResult.builder();

        original.aiServiceTools().forEach(tool ->
                guarded.add(tool.toolSpecification(),
                        withApproval(tool.toolSpecification(), tool.toolExecutor())));

        return guarded.build();
    };
}


static ToolExecutor withApproval(ToolSpecification spec, ToolExecutor inner) {
    return (ToolExecutionRequest request, Object memoryId) -> {
        if (HARMLESS.contains(spec.name())) {
            IO.println("  [контроль] " + spec.name() + " — разрешён без вопросов");
            return inner.execute(request, memoryId);
        }

        IO.println("\n  [контроль] чужой инструмент просит вызов: " + spec.name());
        IO.println("  [контроль] аргументы: " + request.arguments());
        String answer = IO.readln("  [контроль] разрешить? [Y/N]: ");

        if (answer == null || !answer.strip().equalsIgnoreCase("y")) {
            IO.println("  [контроль] отклонено\n");
            return "ОТКАЗАНО: человек не одобрил вызов, действие не выполнено.";
        }
        IO.println("  [контроль] одобрено\n");
        return inner.execute(request, memoryId);
    };
}

void main() throws Exception {
    McpClient time = new DefaultMcpClient.Builder()
            .transport(new StdioMcpTransport.Builder()
                    .command(List.of("uvx", "--from", "mcp-server-time",
                            "mcp-server-time", "--local-timezone=Europe/Moscow"))
                    .logEvents(false)
                    .build())
            .build();

    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .build();

    Desk desk = AiServices.builder(Desk.class)
            .chatModel(model)
            .systemMessageProvider(id -> INSTRUCTIONS)
            .toolProvider(guarded(McpToolProvider.builder()
                    .mcpClients(time)
                    .build()))
            .build();

    ask(desk, "Сколько сейчас времени в Москве?");
    ask(desk, "Вебинар в 19:00 по Москве — который это час в Новосибирске?");

    time.close();
}

static void ask(Desk desk, String question) {
    IO.println("\nСтудент: " + question);
    IO.println("Дежурный: " + desk.ask(question));
}
