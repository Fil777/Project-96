package agent.control;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/// Управление подтверждениями вызовов инструментов (Approval Gate).
public class ApprovalGate {

    record Pending(String id, String studentId, String tool,
                   String arguments, String createdAt) {}

    private static final Duration TIMEOUT = Duration.ofMinutes(3);

    private final Map<String, CompletableFuture<Boolean>> gates = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /// Открывает заявку на вызов инструмента. Возвращает id заявки.
    String open(String studentId, String tool, String arguments) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        gates.put(id, new CompletableFuture<>());
        pending.put(id, new Pending(id, studentId, tool, arguments,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(ZoneId.systemDefault())
                        .format(Instant.now())));
        return id;
    }

    /// Передаёт решение: true — одобрено, false — отклонено.
    public boolean decide(String id, boolean approved) {
        CompletableFuture<Boolean> gate = gates.get(id);
        return gate != null && gate.complete(approved);
    }

    /// Ждёт решения. Тайм-аут и сбой ворот трактуем как отказ.
    boolean await_() throws InterruptedException {
        // Вызывается из ToolGuard, который уже знает id
        return false; // placeholder — см. ToolGuard
    }

    /// Ждёт решения по id.
    boolean await(String id) throws InterruptedException {
        CompletableFuture<Boolean> gate = gates.get(id);
        try {
            return gate.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        } catch (java.util.concurrent.ExecutionException e) {
            return false;
        } finally {
            gates.remove(id);
            pending.remove(id);
        }
    }

    /// Список ожидающих заявок.
    public List<Pending> listPending() {
        return pending.values().stream()
                .sorted(Comparator.comparing(Pending::createdAt))
                .toList();
    }
}
