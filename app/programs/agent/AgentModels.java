package agent;

/// Запрос к агенту: studentId + сообщение.
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
record ChatRequest(String studentId, String message) {}

/// Ответ от агента.
record ChatReply(String reply) {}

/// Справочная информация о студенте для /api/info.
record StudentInfo(String facts, int dialogMessages, boolean hasDialog) {}
