import dev.langchain4j.mcp.client.*;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

void main() throws Exception {
    var mcp = new DefaultMcpClient.Builder()
            .transport(new StreamableHttpMcpTransport.Builder()
                    .url("http://localhost:8385/mcp")
                    .build())
            .build();

    var request = ToolExecutionRequest.builder()
            .name("fullBase")
            .arguments(new ObjectMapper().writeValueAsString(
                    Map.of("area", "ALL", "key", "qwert1234")))
            .build();
    var response = mcp.executeTool(request);

    List<String> records = response.resultText().lines()
            .filter(line -> !line.isBlank())
            .toList();

    records.forEach(IO::println);
    mcp.close();
}
