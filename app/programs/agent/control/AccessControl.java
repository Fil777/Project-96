package agent.control;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// Белый/чёрный списки инструментов и управление доступом по студентам.
public class AccessControl {

    private static final Set<String> WHITELIST = Set.of(
            "userInfo", "moduleInfo", "ruleInfo", "webinarInfo", "semanticSearch");
    private static final Set<String> BLACKLIST = Set.of("showBase", "showLog");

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

    public boolean isBlacklisted(String toolName) {
        return BLACKLIST.contains(toolName);
    }

    boolean isWhitelisted(String toolName) {
        return WHITELIST.contains(toolName);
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
