package agent.control;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// Управление доступом к инструментам с тремя уровнями:
/// публичный — выполняется без подтверждения,
/// конфиденциальный — требует подтверждения,
/// закрытый — запросы не обрабатываются.
public class AccessControl {

    private final Set<String> publicTools;
    private final Set<String> confidentialTools;
    private final Set<String> closedTools;

    public AccessControl(Set<String> publicTools, Set<String> confidentialTools, Set<String> closedTools) {
        this.publicTools = Set.copyOf(publicTools);
        this.confidentialTools = Set.copyOf(confidentialTools);
        this.closedTools = Set.copyOf(closedTools);
    }

    private final Map<String, Set<String>> deniedByStudent = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> approvedByStudent = new ConcurrentHashMap<>();

    public Set<String> getDenied(String studentId) {
        return deniedByStudent.computeIfAbsent(studentId, k -> ConcurrentHashMap.newKeySet());
    }

    public Set<String> getApproved(String studentId) {
        return approvedByStudent.computeIfAbsent(studentId, k -> ConcurrentHashMap.newKeySet());
    }

    void clearFor(String studentId) {
        deniedByStudent.remove(studentId);
        approvedByStudent.remove(studentId);
    }

    /// Публичный — выполняется без подтверждения.
    public boolean isPublic(String toolName) {
        return publicTools.contains(toolName);
    }

    /// Конфиденциальный — требует подтверждения.
    public boolean isConfidential(String toolName) {
        return confidentialTools.contains(toolName);
    }

    /// Закрытый — запросы не обрабатываются.
    public boolean isClosed(String toolName) {
        return closedTools.contains(toolName);
    }

    boolean isDenied(String studentId, String toolName) {
        return getDenied(studentId).contains(toolName);
    }

    void deny(String studentId, String toolName) {
        getDenied(studentId).add(toolName);
    }

    void approve(String studentId, String toolName) {
        getApproved(studentId).add(toolName);
    }
}
