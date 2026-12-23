import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/// Хранилище фактов о студентах в JSON-файлах.
/// Факты — устойчивые предпочтения, извлечённые AI-агентом.
class FactsStore {

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static final Path DATA_DIR;
    static {
        try { DATA_DIR = DataPath.dataDir(FactsStore.class); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    static Path fileFor(String studentId) {
        return DATA_DIR.resolve("pr962-facts-" + studentId + ".json");
    }

    /// Результат операции.
    record Result(boolean ok, java.util.List<String> facts, String error) {
        static Result success(java.util.List<String> facts) {
            return new Result(true, facts, null);
        }
        static Result failure(String message) {
            return new Result(false, java.util.List.of(), message);
        }
    }

    static Result load(String studentId) {
        if (StudentIdUtils.extract(studentId).isEmpty()) {
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            String[] lines = JSON.readValue(fileFor(studentId).toFile(), String[].class);
            if (lines == null) {
                return Result.success(new java.util.ArrayList<>());
            }
            return Result.success(new java.util.ArrayList<>(java.util.List.of(lines)));
        } catch (java.nio.file.NoSuchFileException | java.io.FileNotFoundException absent) {
            return Result.success(new java.util.ArrayList<>());
        } catch (java.io.IOException failure) {
            return Result.failure("не удалось прочитать факты: " + failure.getMessage());
        }
    }

    static Result save(String studentId, java.util.List<String> facts) {
        if (StudentIdUtils.extract(studentId).isEmpty()) {
            return Result.failure("ошибка в номере студенческого билета");
        }
        if (facts == null) facts = java.util.List.of();
        try {
            JSON.writerWithDefaultPrettyPrinter()
                    .writeValue(fileFor(studentId).toFile(), facts);
            return Result.success(java.util.List.of());
        } catch (java.io.IOException failure) {
            return Result.failure("не удалось сохранить факты: " + failure.getMessage());
        }
    }

    static Result delete(String studentId) {
        if (StudentIdUtils.extract(studentId).isEmpty()) {
            return Result.failure("ошибка в номере студенческого билета");
        }
        try {
            java.nio.file.Files.deleteIfExists(fileFor(studentId));
            return Result.success(java.util.List.of());
        } catch (java.io.IOException failure) {
            return Result.failure("не удалось удалить файл фактов: " + failure.getMessage());
        }
    }

    static boolean exists(String studentId) {
        return java.nio.file.Files.exists(fileFor(studentId));
    }
}
