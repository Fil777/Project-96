/// Терминальная утилита к MCP-серверу pr961.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

static final String SERVER_URL = "http://localhost:8385/mcp";
static final String SECRET_KEY = "qwert1234";
static final Duration TIMEOUT = Duration.ofSeconds(30);

// формат границы периода: дата и время с точностью до минуты
static final java.time.format.DateTimeFormatter BOUND_FORMAT =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

static final ObjectMapper JSON = new ObjectMapper();
static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(TIMEOUT)
        .build();

/// MAIN
void main() {
    boolean cycle = true;
    IO.println("Контролёр сервера инструментов школы");
    IO.println("MCP-сервер: " + SERVER_URL + "\n");
    printParams();
    do {
        IO.print("> ");
        String line = IO.readln().strip();
        String[] parts = line.split("\\s+");
        switch (parts[0].toLowerCase()) {
            case ""     -> printParams();
            case "base" -> doBase(parts.length > 1 ? parts[1] : "ALL");
            case "log"  -> doLog(parts);
            case "exit" -> cycle = false;
            default     -> IO.println("Неизвестная команда: " + parts[0]);
        }

        IO.println();
    } while (cycle);
}

/// Вывод справки.
static void printParams() {
    IO.println("Команды:");
    IO.println("  base <область>      — выгрузка базы (без параметра — всё)");
    IO.println("                        области: users, modules, rules, accidents");
    IO.println("  log [с .. по]       — лог за период: границы в формате ГГГГ-ММ-ДД ЧЧ:ММ,");
    IO.println("                        без параметров запрашиваются диалогом,");
    IO.println("                        пустой ввод — начало и конец текущего дня");
    IO.println("  exit                — выход\n");

}

/// Выгрузка базы по одной области или по ALL.
static void doBase(String area) {
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("area", area.toUpperCase());
    args.put("key", SECRET_KEY);

    String answer = callTool("showBase", args);
    if (answer == null) {
        return;   // ошибка уже напечатана
    }

    // showBase отдаёт текст построчно: заголовки секций «=== USERS ===»
    // и по одной строке на запись
    if (answer.startsWith("ОТКАЗАНО") || answer.startsWith("ОШИБКА")
            || answer.startsWith("НЕИЗВЕСТНАЯ ОБЛАСТЬ") || answer.startsWith("Ошибка")) {
        IO.println(answer);
        return;
    }

    IO.println(answer);
}

/// Лог обращений за период. Границы берутся из аргументов команды
/// (log ГГГГ-ММ-ДД ЧЧ:ММ ГГГГ-ММ-ДД ЧЧ:ММ) либо запрашиваются диалогом.
static void doLog(String[] parts) {
    String from;
    String to;

    if (parts.length >= 5) {
        // границы заданы прямо в команде
        from = parts[1] + " " + parts[2];
        to   = parts[3] + " " + parts[4];
        if (!validBound(from) || !validBound(to)) {
            IO.println("Границы должны быть в формате ГГГГ-ММ-ДД ЧЧ:ММ,"
                    + " например: log 2026-12-16 10:00 2026-12-16 18:00");
            return;
        }
    } else {
        // диалог: спрашиваем «с» и «по», пустой ввод — значения по умолчанию
        LocalDate today = LocalDate.now();
        String defaultFrom = today + " 00:00";
        String defaultTo   = today + " 23:59";

        IO.print(" с (ГГГГ-ММ-ДД ЧЧ:ММ) [" + defaultFrom + "]: ");
        String answer = IO.readln().strip();
        from = answer.isBlank() ? defaultFrom : answer;

        IO.print("по (ГГГГ-ММ-ДД ЧЧ:ММ) [" + defaultTo + "]: ");
        answer = IO.readln().strip();
        to = answer.isBlank() ? defaultTo : answer;

        if (!validBound(from)) {
            IO.println("Граница «с» не в формате ГГГГ-ММ-ДД ЧЧ:ММ: " + from);
            return;
        }
        if (!validBound(to)) {
            IO.println("Граница «по» не в формате ГГГГ-ММ-ДД ЧЧ:ММ: " + to);
            return;
        }
    }

    // собственно обработка
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("date_time_from", from);
    args.put("date_time_to",   to);
    args.put("key", SECRET_KEY);

    String answer = callTool("showLog", args);
    if (answer == null) {
        return;
    }

    // showLog отдаёт либо JSON-массив записей лога, либо текст ошибки.
    // Пробуем разобрать как JSON: если не массив — печатаем как есть.
    JsonNode parsed;
    try {
        parsed = JSON.readTree(answer);
    } catch (Exception malformed) {
        parsed = null;
    }

    if (parsed == null || !parsed.isArray()) {
        IO.println(answer);
        return;
    }

    IO.println("Лог с " + from + " по " + to + ", записей: " + parsed.size() + "\n");

    System.out.printf("%-25s %-30s %s%n", "ВРЕМЯ", "СЕРВИС", "ПАРАМЕТРЫ");
    System.out.printf("%-25s %-30s %s%n", "-".repeat(23), "-".repeat(28), "-".repeat(40));

    for (JsonNode record : parsed) {
        String time = record.hasNonNull("time") ? record.path("time").asText() : "?";
        String service = record.hasNonNull("service") ? record.path("service").asText() : "?";
        String params = record.hasNonNull("params") ? record.path("params").toString() : "{}";

        System.out.printf("%-25s %-30s %s%n", time, service, params);
    }
}

// проверка границы: строка «ГГГГ-ММ-ДД ЧЧ:ММ», год от 2000, месяц 01–12,
// день 01–31 (без учёта длины месяца), часы 00–23, минуты 00–59
static boolean validBound(String bound) {
    return bound.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")
            && bound.compareTo("2000-01-01 00:00") >= 0
            && bound.compareTo("2099-12-31 23:59") <= 0;
}

/// Вызов инструмента MCP-сервера напрямую по JSON-RPC.
/// Собирает запрос tools/call, из ответа достаёт текст content[0].text.
/// Возвращает текст или null, если связи нет либо сервер ответил ошибкой.
static int nextId = 100001;
static String callTool(String name, Map<String, Object> args) {
    try {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", args);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", "tools/call");
        body.put("params", params);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(SERVER_URL))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();

        HttpResponse<String> response =
                HTTP.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            IO.println("Ошибка " + response.statusCode() + " от сервера");
            return null;
        }

        JsonNode reply = JSON.readTree(response.body());
        if (reply.has("error")) {
            IO.println("Сервер ответил ошибкой: " + reply.path("error").path("message").asText());
            return null;
        }

        JsonNode content = reply.path("result").path("content");
        if (!content.isArray() || content.isEmpty()) {
            IO.println("Сервер вернул пустой ответ");
            return null;
        }
        return content.get(0).path("text").asText();

    } catch (Exception failure) {
        IO.println("Нет связи с сервером " + SERVER_URL + ": " + failure.getMessage());
        IO.println("Запустите сервер: ./gradlew pr961");
        return null;
    }
}
