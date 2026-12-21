package theseus.agent.pipeline

import theseus.agent.expense.EXPENSE_TOOL
import theseus.agent.llm.ToolDefinition
import theseus.agent.texts.Texts

internal object TurnTools {
    val reminderNames =
        setOf(
            "create_reminder",
            "list_reminders",
            "find_reminders",
            "get_reminder",
            "update_reminder",
            "delete_reminder",
            "pause_reminder",
            "resume_reminder",
            "snooze_reminder",
        )
    private val descriptions = Texts.load("llm/reminder-tools.properties")

    fun compact(definition: ToolDefinition): ToolDefinition = definition.copy(description = descriptions.get(definition.name))

    fun definitions(
        shared: List<ToolDefinition>,
        expense: ToolDefinition?,
        reference: ReplyReference?,
        expenseReply: Boolean,
        reminderRound: Boolean,
    ): List<ToolDefinition> =
        shared.filter {
            when {
                expenseReply -> it.name == DialogReplies.TOOL_NAME
                reference != null -> !reference.hides(it.name)
                else -> true
            }
        } + listOfNotNull(expense?.takeIf { reference == null && !reminderRound })

    fun isMixed(names: List<String>): Boolean = EXPENSE_TOOL in names && names.size != 1
}
