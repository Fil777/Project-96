import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/// Общий движок семантического поиска (RAG) на базе Qdrant + Ollama.
/// Переиспользуется Pr961 (MCP-сервер) и Pr962 (HTTP-агент).
class RagEngine {

    private final dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore embeddingStore;
    private final dev.langchain4j.model.embedding.EmbeddingModel embedder;
    private final String qdrantHost;
    private final int qdrantPort;
    private final String collectionName;
    private final int dimensions;
    private final int maxResults;
    private final double minScore;

    boolean active() {
        return embeddingStore != null && embedder != null;
    }

    /// Добавляет одну текстовую секцию в хранилище эмбеддингов.
    void addEmbedding(dev.langchain4j.data.segment.TextSegment segment) {
        if (embeddingStore != null && embedder != null) {
            try {
                embeddingStore.add(embedder.embed(segment).content(), segment);
            } catch (Exception e) {
                IO.println("  [ошибка индексации] " + rootCause(e));
            }
        }
    }

    /// Инициализация Qdrant + Ollama для семантического поиска.
    /// Пересоздаёт коллекцию для воспроизводимости.
    static RagEngine init(AppConfig config, Consumer<RagEngine> onIndex) throws Exception {
        try {
            IO.println("\nИнициализация семантического поиска...");

            dev.langchain4j.model.ollama.OllamaEmbeddingModel embedder =
                    dev.langchain4j.model.ollama.OllamaEmbeddingModel.builder()
                            .baseUrl(config.embedUrl())
                            .modelName(config.embedModel())
                            .build();

            try (var client = new io.qdrant.client.QdrantClient(
                    io.qdrant.client.QdrantGrpcClient.newBuilder(config.qdrantHost(), config.qdrantPort(), false).build())) {
                if (client.collectionExistsAsync(config.qdrantCollection()).get()) {
                    client.deleteCollectionAsync(config.qdrantCollection()).get();
                }
                client.createCollectionAsync(config.qdrantCollection(),
                        io.qdrant.client.grpc.Collections.VectorParams.newBuilder()
                                .setSize(config.qdrantDimensions())
                                .setDistance(io.qdrant.client.grpc.Collections.Distance.Cosine)
                                .build()).get();
            }

            dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore store =
                    dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore.builder()
                            .host(config.qdrantHost())
                            .port(config.qdrantPort())
                            .collectionName(config.qdrantCollection())
                            .build();

            RagEngine engine = new RagEngine(
                    store, embedder,
                    config.qdrantHost(), config.qdrantPort(),
                    config.qdrantCollection(), config.qdrantDimensions(),
                    config.ragMaxResults(), config.ragMinScore());

            onIndex.accept(engine);

            IO.println("  Проиндексировано записей: " + 0 // обновляется вызывающей стороной
                    + ", размерность вектора: " + config.qdrantDimensions());
            IO.println("  Семантический поиск активирован");
            return engine;

        } catch (Exception e) {
            IO.println("  Семантический поиск недоступен: " + rootCause(e));
            IO.println("  Запустите Ollama и Qdrant: docker compose -f infra/qdrant-compose.yml up");
            return new RagEngine(null, null, null, 0, null, 0, 0, 0.0);
        }
    }

    private RagEngine(
            dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore store,
            dev.langchain4j.model.embedding.EmbeddingModel embedder,
            String qdrantHost, int qdrantPort,
            String collectionName, int dimensions,
            int maxResults, double minScore) {
        this.embeddingStore = store;
        this.embedder = embedder;
        this.qdrantHost = qdrantHost;
        this.qdrantPort = qdrantPort;
        this.collectionName = collectionName;
        this.dimensions = dimensions;
        this.maxResults = maxResults;
        this.minScore = minScore;
    }

    /// Поиск по смыслу: возвращает список совпадений или пустой список.
    List<RagHit> search(String query) {
        if (embeddingStore == null || embedder == null) {
            return List.of();
        }
        try {
            dev.langchain4j.data.embedding.Embedding asked = embedder.embed(query).content();
            List<dev.langchain4j.store.embedding.EmbeddingMatch<dev.langchain4j.data.segment.TextSegment>> found =
                    embeddingStore.search(
                            dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder()
                                    .queryEmbedding(asked)
                                    .maxResults(maxResults)
                                    .minScore(minScore)
                                    .build()).matches();

            List<RagHit> hits = new ArrayList<>();
            for (var match : found) {
                hits.add(new RagHit(
                        match.score(),
                        match.embedded().text(),
                        match.embedded().metadata().getString("code"),
                        match.embedded().metadata().getString("area")));
            }
            return hits;
        } catch (Exception e) {
            IO.println("  [ошибка поиска] " + rootCause(e));
            return List.of();
        }
    }

    /// Результат RAG-поиска: одна запись.
    record RagHit(double score, String text, String code, String area) {}

    /// Формирует текстовую справку из результатов поиска для подачи агенту.
    static String formatRagSuggestion(List<RagHit> hits) {
        if (hits.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(
                "\n\nУмный поиск по базе нашёл близкие по смыслу записи "
                        + "(это справка, основные данные всё равно бери из инструментов):\n");
        for (var hit : hits) {
            sb.append("  близость ").append(String.format("%.2f", hit.score))
                    .append(": ").append(hit.text()).append("\n");
        }
        return sb.toString();
    }

    static String rootCause(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
    }
}
