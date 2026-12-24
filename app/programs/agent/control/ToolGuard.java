package agent.control;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;

/// Обёртка над ToolExecutor: проверяет whitelist/blacklist и требует
/// подтверждения через ApprovalGate перед выполнением.
public class ToolGuard {

    private final ToolExecutor delegate;
    private final ApprovalGate approvalGate;
    private final AccessControl accessControl;
    private final String studentId;
    private final String toolName;

    public ToolGuard(ToolExecutor delegate,
              ApprovalGate approvalGate, AccessControl accessControl,
              String studentId, String toolName) {
        this.delegate = delegate;
        this.approvalGate = approvalGate;
        this.accessControl = accessControl;
        this.studentId = studentId;
        this.toolName = toolName;
    }

    /// Выполняет инструмент с проверкой доступа.
    public String execute(String arguments) {
        // Чёрный список — администраторские сервисы
        if (accessControl.isBlacklisted(toolName)) {
            return "НЕДОПУСТИМЫЙ ИНСТРУМЕНТ: " + toolName + " — только для администратора.";
        }
        // Запрещено — молча отклоняем
        if (accessControl.isDenied(studentId, toolName)) {
            return "ОТКАЗАНО: ранее в этом ответе человек запретил вызовы "
                    + "этого инструмента. Не повторяйте вызов, ответьте "
                    + "тем, что уже известно, или скажите, что данных нет.";
        }
        // Белый список — без вопросов
        if (accessControl.isWhitelisted(toolName)) {
            return delegate.execute(
                    ToolExecutionRequest.builder()
                            .name(toolName)
                            .arguments(arguments)
                            .build(), studentId);
        }
        // Уже одобрен в этом ответе
        if (accessControl.getApproved(studentId).contains(toolName)) {
            return delegate.execute(
                    ToolExecutionRequest.builder()
                            .name(toolName)
                            .arguments(arguments)
                            .build(), studentId);
        }
        // Первый вызов — открываем заявку
        String id = approvalGate.open(studentId, toolName, arguments);
        agent.StudentIdUtils.print("  [контроль] заявка " + id + ": " + toolName
                + " " + arguments, null);

        boolean decision;
        try {
            decision = approvalGate.await(id);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            decision = false;
        }

        if (!decision) {
            accessControl.deny(studentId, toolName);
            agent.StudentIdUtils.print("  [контроль] заявка " + id + ": отклонено", null);
            return "ОТКАЗАНО: человек не одобрил вызов и запретил повторные "
                    + "попытки этого инструмента. Не вызывайте его снова.";
        }

        accessControl.approve(studentId, toolName);
        agent.StudentIdUtils.print("  [контроль] заявка " + id + ": одобрено", null);
        return delegate.execute(
                ToolExecutionRequest.builder()
                        .name(toolName)
                        .arguments(arguments)
                        .build(), studentId);
    }
}
