/// Интерфейс веб-агента: принимает вопрос студента и возвращает ответ.
interface WebDesk {
    String ask(@dev.langchain4j.service.MemoryId String studentId,
               @dev.langchain4j.service.UserMessage String question);
}
