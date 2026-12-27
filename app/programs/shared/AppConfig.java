package shared;

/// Глобальная конфигурация приложения Pr96.
/// Единый источник правды для PORT, SECRET_KEY, URL'ов, моделей и параметров Qdrant/Ollama.
public record AppConfig(
    int mcpPort,
    int agentPort,
    String baseUrl,
    String model,
    java.time.Duration modelTimeout,
    int contextBuffer,
    int maxSavedMessages,
    boolean printDebugInfo,
    String mcpUrl,
    String embedUrl,
    String embedModel,
    int qdrantDimensions,
    String qdrantCollection,
    String qdrantHost,
    int qdrantPort,
    int ragMaxResults,
    double ragMinScore,
    String secretKey
) {
    private static final String SECRET_KEY = new Crypt(16).intToString(
            new int[] {515, 509, 411, 514, 512, 115, 114, 113, 112});

    public static final AppConfig DEFAULT = new AppConfig(
        8385,
        8381,
        "http://mira-8961:11434",
        "qwen4:35b-a3b",
        java.time.Duration.ofMinutes(5),
        16384,
        20,
        true,
        "http://localhost:8385/mcp",
        "http://localhost:11434",
        "bge-m3",
        1024,
        "instruments-base",
        "localhost",
        6334,
        2,
        0.7,
        SECRET_KEY
    );
}
