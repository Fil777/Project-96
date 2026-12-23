package school;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/// Крошечный движок графа: узлы, рёбра с условиями и состояние, которое
/// путешествует между ними.
///
/// В LangChain4j готового графа нет, и это к лучшему: всё, что нужно курсу,
/// умещается в семьдесят строк, и в них видно каждое решение.
///
/// Движок нарочно пошаговый. Он не прогоняет граф до конца сам, а выполняет
/// ОДИН узел и возвращает снимок — где мы теперь и с каким состоянием.
/// Из этого бесплатно получаются и события, и пауза на человеке, и чекпоинты:
/// снимок — это обычный объект, его можно сохранить и вернуться к нему.
///
/// @param <S> тип состояния; должен быть неизменяемым — иначе снимок
///            перестанет быть снимком
public final class Flow<S> {

    /// Имя последнего снимка: граф отработал, идти больше некуда.
    public static final String DONE = "(конец)";

    /// Где мы находимся и что несём. Это и есть чекпоинт.
    public record Snapshot<S>(String nodeId, S state) {

        public boolean done() {
            return DONE.equals(nodeId);
        }
    }

    private record Edge<S>(String from, String to, Predicate<S> when) {}

    private final String startId;
    private final Map<String, UnaryOperator<S>> nodes;
    private final List<Edge<S>> edges;

    private Flow(String startId, Map<String, UnaryOperator<S>> nodes, List<Edge<S>> edges) {
        this.startId = startId;
        this.nodes = nodes;
        this.edges = edges;
    }

    public Snapshot<S> start(S state) {
        return new Snapshot<>(startId, state);
    }

    /// Выполняет узел из снимка и возвращает следующий снимок.
    /// Если идти некуда, снимок будет с именем DONE — но с состоянием:
    /// результат последнего узла терять нельзя.
    public Snapshot<S> step(Snapshot<S> at) {
        UnaryOperator<S> node = nodes.get(at.nodeId());
        if (node == null) {
            throw new IllegalStateException("нет узла с именем " + at.nodeId());
        }

        S next = node.apply(at.state());

        // Узел не знает, куда идти дальше. Это решают рёбра — и решают
        // по состоянию, а не по тому, кто их спросил.
        return edges.stream()
                .filter(edge -> edge.from().equals(at.nodeId()))
                .filter(edge -> edge.when().test(next))
                .findFirst()
                .map(edge -> new Snapshot<>(edge.to(), next))
                .orElseGet(() -> new Snapshot<>(DONE, next));
    }

    public static <S> Builder<S> from(String startId) {
        return new Builder<>(startId);
    }

    public static final class Builder<S> {

        private final String startId;
        private final Map<String, UnaryOperator<S>> nodes = new LinkedHashMap<>();
        private final List<Edge<S>> edges = new ArrayList<>();

        private Builder(String startId) {
            this.startId = startId;
        }

        public Builder<S> node(String id, UnaryOperator<S> work) {
            nodes.put(id, work);
            return this;
        }

        public Builder<S> edge(String from, String to) {
            return edge(from, to, state -> true);
        }

        public Builder<S> edge(String from, String to, Predicate<S> when) {
            edges.add(new Edge<>(from, to, when));
            return this;
        }

        public Flow<S> build() {
            for (Edge<S> edge : edges) {
                if (!nodes.containsKey(edge.from()) || !nodes.containsKey(edge.to())) {
                    throw new IllegalStateException("ребро ведёт в несуществующий узел: "
                            + edge.from() + " -> " + edge.to());
                }
            }
            return new Flow<>(startId, nodes, edges);
        }
    }
}
