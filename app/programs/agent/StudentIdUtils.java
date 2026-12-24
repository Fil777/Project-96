package agent;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/// Утилиты для работы с номерами студенческих билетов.
public class StudentIdUtils {

    /// Выделение номера студента из строки (ровно 6 цифр).
    public static String extract(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\b\\d{6}\\b");
        java.util.regex.Matcher matcher = pattern.matcher(input.toUpperCase());
        return matcher.find() ? matcher.group() : "";
    }

    /// Выделение номера студента из списка строк.
    public static String extract(java.util.List<String> facts) {
        return facts.stream()
                .map(f -> extract(f))
                .filter(code -> !code.isBlank())
                .findFirst()
                .orElse("");
    }

    /// Удаление дубликатов строк без учёта регистра.
    public static java.util.List<String> deduplicate(java.util.List<String> list) {
        if (list == null || list.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        java.util.Map<String, String> normalized = new java.util.LinkedHashMap<>();
        for (String str : list) {
            if (str == null) continue;
            String key = str.trim().toLowerCase();
            normalized.putIfAbsent(key, str);
        }
        return new java.util.ArrayList<>(normalized.values());
    }

    /// Вывод в терминал с временем.
    public static void print(String message, shared.AppConfig config) {
        if (config != null && config.printDebugInfo() && message != null && !message.isEmpty()) {
            IO.println(LocalDateTime.now().format(
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                            .withZone(ZoneId.systemDefault())) + " " + message);
        }
    }
}
