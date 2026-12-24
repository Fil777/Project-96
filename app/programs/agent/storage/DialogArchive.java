package agent.storage;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Files;
import agent.StudentIdUtils;
import shared.DataPath;

/// Хранилище диалогов студентов: реализация ChatMemoryStore для langchain4j.
/// Сообщения сериализуются в JSON-файлы.
public class DialogArchive implements dev.langchain4j.store.memory.chat.ChatMemoryStore {

    private static final Path DATA_DIR;
    static {
        try { DATA_DIR = DataPath.dataDir(DialogArchive.class); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    static Path fileFor(Object studentId) {
        return DATA_DIR.resolve("pr962-dialog-" + studentId + ".json");
    }

    record Result(boolean ok, java.util.List<dev.langchain4j.data.message.ChatMessage> messages, String error) {
        static Result success(java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
            return new Result(true, messages, null);
        }
        static Result failure(String message) {
            return new Result(false, java.util.List.of(), message);
        }
    }

    @Override
    public java.util.List<dev.langchain4j.data.message.ChatMessage> getMessages(Object studentId) {
        return load(studentId).messages();
    }

    @Override
    public void updateMessages(Object studentId, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        save(studentId, messages);
    }

    @Override
    public void deleteMessages(Object studentId) {
        delete(studentId);
    }

    private Result load(Object studentId) {
        if (agent.StudentIdUtils.extract(studentId.toString()).isEmpty()) {
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            Path file = fileFor(studentId);
            return java.nio.file.Files.exists(file)
                    ? Result.success(dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson(
                            java.nio.file.Files.readString(file)))
                    : Result.success(java.util.List.of());
        } catch (java.nio.file.NoSuchFileException | java.io.FileNotFoundException absent) {
            return Result.success(java.util.List.of());
        } catch (java.io.IOException failure) {
            return Result.failure("не удалось прочитать архив: " + failure.getMessage());
        }
    }

    private void save(Object studentId, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        if (StudentIdUtils.extract(studentId.toString()).isEmpty()) return;
        if (messages == null) messages = java.util.List.of();
        try {
            java.nio.file.Files.writeString(fileFor(studentId),
                    dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson(
                            lastMessages(messages)));
        } catch (java.io.IOException e) {
            IO.println("[ошибка сохранения диалога] " + e.getMessage());
        }
    }

    private void delete(Object studentId) {
        if (StudentIdUtils.extract(studentId.toString()).isEmpty()) return;
        try {
            java.nio.file.Files.deleteIfExists(fileFor(studentId));
        } catch (java.io.IOException e) {
            IO.println("[ошибка удаления диалога] " + e.getMessage());
        }
    }

    private java.util.List<dev.langchain4j.data.message.ChatMessage> lastMessages(
            java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        // обрезка до MAX_SAVED_MESSAGES = 20
        int limit = 20;
        if (messages.size() <= limit) return messages;
        return new java.util.ArrayList<>(messages.subList(messages.size() - limit, messages.size()));
    }

    public static boolean exists(Object studentId) {
        return java.nio.file.Files.exists(fileFor(studentId));
    }

    public static int count(Object studentId) {
        try {
            Path file = fileFor(studentId);
            if (!java.nio.file.Files.exists(file)) return 0;
            String content = java.nio.file.Files.readString(file);
            var msgs = dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson(content);
            return msgs.size();
        } catch (Exception e) {
            return -1;
        }
    }
}
