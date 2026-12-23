import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/// Управление подтверждениями вызовов инструментов (Approval Gate).
/// Работает на виртуальном потоке, блокирующее ожидание дёшево.
class ApprovalGate {

    record Pending(String id, String studentId, String tool,
                   String arguments, String createdAt) {}

    private static final java.time.Duration TIMEOUT = java.time.Duration.ofMinutes(3);

    private final java.util.Map<String, java.util.concurrent.CompletableFuture<Boolean>> gates =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Pending> pending =
            new java.util.concurrent.ConcurrentHashMap<>();

    /// Открывает заявку на вызов инструмента. Возвращает id заявки.
    String open(String studentId, String tool, String arguments) {
        String id = java.util.UUID.randomUUID().toString().substring(0, 8);
        gates.put(id, new java.util.concurrent.CompletableFuture<>());
        pending.put(id, new Pending(id, studentId, tool, arguments,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(ZoneId.systemDefault())
                        .format(java.time.Instant.now())));
        return id;
    }

    /// Передаёт решение: true — одобрено, false — отклонено.
    boolean decide(String id, boolean approved) {
        java.util.concurrent.CompletableFuture<Boolean> gate = gates.get(id);
        return gate != null && gate.complete(approved);
    }

    /// Ждёт решения. Тайм-аут и сбой ворот трактуем как отказ.
    boolean await_(String id) throws InterruptedException {
        java.util.concurrent.CompletableFuture<Boolean> gate = gates.get(id);
        try {
            return gate.get(TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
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
    java.util.List<Pending> listPending() {
        return pending.values().stream()
                .sorted(java.util.Comparator.comparing(Pending::createdAt))
                .toList();
    }
}
