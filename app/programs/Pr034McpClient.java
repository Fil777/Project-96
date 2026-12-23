/// Инструменты со стороны: агент берёт их у MCP-сервера.
///
/// Сервер из прошлого урока — отдельная программа. Здесь агент запускает её,
/// спрашивает список инструментов и пользуется ими так, будто это его
/// собственные методы.
///
/// Ключевое слово — «спрашивает». Мы нигде не перечисляем, что умеет сервер:
/// список приезжает по протоколу, и добавление там нового инструмента
/// не потребует ни строчки правок здесь.

import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import java.util.List;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";

static final String INSTRUCTIONS = """
        Вы ассистент продюсера онлайн-школы. Сведения о модулях и вебинарах
        берёте ТОЛЬКО из инструментов и отвечаете строго по их ответу.
        Если данных нет — честно скажите. Кратко и всегда по-русски.""";

interface Producer {
    String ask(String question);
}

void main() throws Exception {
    // Сервер запускается как обычный процесс: команда, аргументы, и всё.
    // Тот же приём сработает для чужого сервера на любом языке.
    McpClient mcp = new DefaultMcpClient.Builder()
            .transport(new StdioMcpTransport.Builder()
                    // Gradle запускает JavaExec из каталога модуля app,
                    // поэтому корневой wrapper находится на уровень выше.
                    .command(List.of("../gradlew", "-q", "--console=plain", "pr033"))
                    .logEvents(false)
                    .build())
            .build();

    IO.println("Инструменты, о которых сервер рассказал сам:");
    mcp.listTools().forEach(tool ->
            IO.println("  " + tool.name() + " — " + tool.description()));

    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .build();

    Producer producer = AiServices.builder(Producer.class)
            .chatModel(model)
            .systemMessageProvider(id -> INSTRUCTIONS)
            // Инструменты приезжают целиком: перечислять их вручную не нужно.
            .toolProvider(McpToolProvider.builder()
                    .mcpClients(mcp)
                    .build())
            .build();

    ask(producer, "В каком состоянии модуль M-02?");
    ask(producer, "Есть ещё места на вебинар W-07?");
    ask(producer, "Сколько стоит курс?");

    mcp.close();
}

static void ask(Producer producer, String question) {
    IO.println("\nПродюсер: " + question);
    IO.println("Ассистент: " + producer.ask(question));
}
