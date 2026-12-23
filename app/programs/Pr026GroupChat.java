/// Group Chat: участники за одним столом, каждый видит реплики остальных.
///
/// В веере трое отвечали независимо и друг друга не слышали. Здесь они говорят
/// по очереди, и каждый следующий читает всё сказанное до него — поэтому может
/// согласиться, возразить или уточнить.
///
/// Сборщика в LangChain4j нет. Круглый стол — это цикл по участникам,
/// а «общая память» — обычная стенограмма, которая уезжает в вопрос.

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;
import java.util.ArrayList;
import java.util.List;

static final String BASE_URL = "http://mira-8961:11434";
static final String MODEL = "qwen3:30b";
static final int ROUNDS = 2;

static final String TOPIC = """
        Планёрка курса. Вопрос: делать ли отдельный урок про то, как агент
        хранит разговор в базе данных, или это уместится в общий урок про память?""";

interface Member {
    String speak(String transcript);
}

record Seat(String name, Member member) {}

static Seat seat(ChatModel model, String name, String role) {
    return new Seat(name, AiServices.builder(Member.class)
            .chatModel(model)
            .systemMessageProvider(id -> role + """
                    Вам присылают тему планёрки и стенограмму уже сказанного.
                    Если до вас кто-то высказался — обязательно отреагируйте
                    на его довод: согласитесь и дополните или возразите
                    и объясните почему. Два-три предложения, только по-русски.
                    Не повторяйте сказанное дословно.""")
            .build());
}

void main() {
    ChatModel model = OllamaChatModel.builder()
            .baseUrl(BASE_URL)
            .modelName(MODEL)
            .build();

    List<Seat> table = List.of(
            seat(model, "Методист", "Вы методист курса, отстаиваете пользу для студента."),
            seat(model, "Продюсер", "Вы продюсер курса, считаете сроки и объём записи."),
            seat(model, "Скептик", "Вы скептик в команде, ищете слабые места в предложениях."));

    Seat manager = seat(model, "Руководитель", "Вы заведующий курсом, принимаете окончательные решения,"
        + "исходя из взвешенных оценок полезности предложений для студентов и трудоёмкости реализации предложений. "
        + "Вам надо удержать курс в пределах разумного времени его освоения "
        + " и в пределах достаточной простоты для понимания студентами.");

    IO.println("Тема:\n" + TOPIC + "\n");

    // Стенограмма — вся «общая память» круглого стола. Никакой магии:
    // текст, который дописывается и целиком уезжает следующему участнику.
    var transcript = new ArrayList<String>();

    for (int round = 1; round <= ROUNDS; round++) {
        IO.println("=== Круг " + round + " ===\n");

        for (Seat seat : table) {
            String said = seat.member().speak(brief(transcript));
            // ⚠️ Имя говорящего в стенограмму дописываем МЫ. Модель своих
            // реплик от чужих не отличает, если их не пометить.
            transcript.add(seat.name() + ": " + said);
            IO.println("--- " + seat.name() + " ---\n" + said + "\n");
        }
    }

    String decision = manager.member().speak(brief(transcript));
    IO.println("--- " + manager.name() + " ---\n" + decision + "\n");

    IO.println("[реплик в стенограмме: " + transcript.size() + "]");

}

static String brief(List<String> transcript) {
    if (transcript.isEmpty()) {
        return TOPIC + "\n\nВы высказываетесь первым.";
    }
    return TOPIC + "\n\nСтенограмма обсуждения:\n" + String.join("\n", transcript);
}
