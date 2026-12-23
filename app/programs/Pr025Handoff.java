/// Handoff: приёмная передаёт разговор специалисту.
///
/// В конвейере порядок задан заранее, в веере работают все сразу. Здесь выбор
/// делается по ходу: приёмная читает обращение и передаёт его тому, кто в нём
/// разбирается, — дальше отвечает уже он.
///
/// Готового HandoffBuilder в LangChain4j нет. Собираем руками, и получается
/// двадцать строк: решение приёмной приходит по схеме, а дальше обычный поиск
/// по карте отделов.

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import java.util.LinkedHashMap;
import java.util.Map;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";

/// Решение приёмной. Схема не оставляет выбора в формате: одно из трёх слов
/// плюс причина — её показываем человеку, чтобы передача не выглядела магией.
record Handoff(String desk, String reason) {}

interface Reception {

    @SystemMessage("""
            Вы приёмная студенческой поддержки онлайн-школы. Прочитайте обращение
            и определите, какому отделу его передать. Поле desk заполните ровно
            одним словом: «запись» — доступы, оплата, сроки обучения;
            «техника» — платформа, видео, задания; «дежурный» — обращение
            не требует специалиста, например благодарность или приветствие.
            В поле reason напишите одной фразой, почему именно так.""")
    Handoff route(String request);
}

interface Desk {
    String answer(String request);
}

static Desk desk(ChatModel model, String instructions) {
    return AiServices.builder(Desk.class)
            .chatModel(model)
            .systemMessageProvider(id -> instructions
                    + " Разговор передали вам — отвечайте студенту сами,"
                    + " кратко и по делу, только по-русски.")
            .build();
}

/// Стол для студентов: короткое имя-код + полное название + агент.
record DeskEntry(String name, Desk desk) {}

void main() {
    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .build();

    ChatModel strict = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .responseFormat(ResponseFormat.JSON)
            .build();

    Reception reception = AiServices.create(Reception.class, strict);

    Map<String, DeskEntry> desks = new LinkedHashMap<>();
    desks.put("запись",
            new DeskEntry("Отдел регистрации студентов",
                    desk(model, "Вы отдел записи на курс: доступ, оплата, сроки.")));
    desks.put("техника",
            new DeskEntry( "Служба технической поддержки",
                    desk(model, "Вы техподдержка курса: платформа, видео, задания.")));
    desks.put("дежурный",
            new DeskEntry("Дежурный приёмной студенческой поддержки",
                    desk(model, "Вы дежурный приёмной студенческой поддержки.")));

    // Тот, кто отвечает, когда не подошёл никто. Без него приёмная передаст
    // благодарность в техподдержку — просто потому, что других вариантов нет.
    //Desk fallback = desk(model, "Вы дежурный приёмной студенческой поддержки.");

    handle(reception, desks, "Оплатил курс вчера, но доступ к модулю M-02 не открылся.");
    handle(reception, desks, "Видео к уроку не запускается: крутится загрузка.");
    handle(reception, desks, "Хочу поблагодарить куратора, всё отлично!");
}

static void handle(Reception reception, Map<String, DeskEntry> desks, String request) {
    IO.println("\n=== Студент: " + request + " ===");

    Handoff decision = reception.route(request);
    String target = decision.desk() == null ? "дежурный" : decision.desk().trim().toLowerCase();

    // Специалисту уходит ИСХОДНЫЙ вопрос, а не пересказ приёмной: иначе он
    // получит «вам передали обращение» и начнёт переспрашивать.
    DeskEntry chosen = desks.get(target);

    IO.println("  [передача] " + target + " — " + decision.reason());
    IO.println("=== Отвечает " + chosen.name + " ===\n" + chosen.desk.answer(request));
}
