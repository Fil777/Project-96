package shared;

import java.nio.file.Path;
import java.nio.file.Files;
import java.net.URI;
import java.net.URL;

/// Утилита для получения пути к директории data.
/// Ищет data/ рядом с compiled classes или относительно user.dir.
public class DataPath {

    private static final Path DATA_DIR;
    static {
        try {
            DATA_DIR = findDataDir();
        } catch (Exception e) {
            throw new RuntimeException("Не удалось найти dataDir: " + e.getMessage(), e);
        }
    }

    /// Ищет dataDir, перебирая варианты.
    public static Path findDataDir() throws Exception {
        // 1. Через getResource — ищем любой класс из pr96
        URL resource = DataPath.class.getResource("/McpServer.class");
        if (resource != null) {
            URI uri = resource.toURI();
            if (uri.getScheme().equals("file")) {
                Path classPath = Path.of(uri);
                Path parent = classPath.getParent();
                // data/ может быть в parent (IDE) или parent.getParent() (Gradle)
                Path dataInParent = parent.resolve("data");
                if (Files.exists(dataInParent)) return dataInParent;
                Path dataInGrandparent = parent.getParent().resolve("data");
                if (Files.exists(dataInGrandparent)) return dataInGrandparent;
            }
        }

        // 2. Fallback: относительно user.dir (корень проекта)
        String userDir = System.getProperty("user.dir");
        if (userDir != null) {
            // Пробуем несколько вариантов пути
            String[] candidates = {
                "programs/data",
                "../programs/data",
                "data"
            };
            for (String c : candidates) {
                Path p = Path.of(userDir, c);
                if (Files.exists(p)) return p;
            }
        }

        // 3. Ещё fallback: data/ в текущей папке
        return Path.of("data");
    }

    /// Возвращает Path к директории data/ относительно location класса.
    public static Path dataDir(Class<?> fromClass) throws Exception {
        return DATA_DIR;
    }

    /// Возвращает Path к файлу в директории data/.
    public static Path dataFile(Class<?> fromClass, String fileName) throws Exception {
        return DATA_DIR.resolve(fileName);
    }

    /// Возвращает Path к файлу фактов студента.
    static Path factsFile(Class<?> fromClass, String studentId) throws Exception {
        return dataFile(fromClass, "pr962-facts-" + studentId + ".json");
    }

    /// Возвращает Path к файлу диалога студента.
    static Path dialogFile(Class<?> fromClass, Object studentId) throws Exception {
        return dataFile(fromClass, "pr962-dialog-" + studentId + ".json");
    }
}
