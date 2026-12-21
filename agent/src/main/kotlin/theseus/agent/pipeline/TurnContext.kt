package theseus.agent.pipeline

import theseus.agent.core.CoreUser
import theseus.agent.dialog.DialogSession
import theseus.agent.expense.ExpenseFlow
import theseus.agent.expense.ExpenseLink
import theseus.agent.llm.Role
import theseus.agent.system.TopicExpectation
import theseus.agent.system.TopicExpectations

internal sealed interface ReplyTarget {
    data object NoReply : ReplyTarget

    data class ExpenseReply(
        val link: ExpenseLink,
    ) : ReplyTarget

    data class ReminderReply(
        val reference: ReplyReference,
    ) : ReplyTarget

    data class UnknownReply(
        val reference: ReplyReference,
    ) : ReplyTarget

    data class TopicReply(
        val expectation: TopicExpectation?,
    ) : ReplyTarget

    data class Unavailable(
        val text: String,
    ) : ReplyTarget
}

internal data class TurnContext(
    val target: ReplyTarget,
    val recentExpense: ExpenseLink?,
    val recentEvent: String? = null,
) {
    val expenseReply: ExpenseLink? get() = (target as? ReplyTarget.ExpenseReply)?.link

    val reference: ReplyReference?
        get() =
            when (target) {
                is ReplyTarget.ReminderReply -> target.reference
                is ReplyTarget.UnknownReply -> target.reference
                else -> null
            }

    companion object {
        suspend fun resolve(
            user: CoreUser,
            messageId: Long?,
            session: DialogSession?,
            expenses: ExpenseFlow?,
            reminders: ReplyTargets,
            expectations: TopicExpectations?,
            eventId: String,
        ): TurnContext {
            val previous = session?.entries?.lastOrNull { it.role == Role.ASSISTANT && it.eventId != eventId }?.eventId
            if (messageId == null) {
                return TurnContext(ReplyTarget.NoReply, previous?.let { expenses?.recent(user, it) }, previous)
            }
            val target = resolveTarget(user, messageId, previous, expenses, reminders, expectations)
            return TurnContext(target, null)
        }

        private suspend fun resolveTarget(
            user: CoreUser,
            messageId: Long,
            previous: String?,
            expenses: ExpenseFlow?,
            reminders: ReplyTargets,
            expectations: TopicExpectations?,
        ): ReplyTarget =
            topicReply(user, messageId, previous, expectations)
                ?: expenses?.link(user, messageId)?.let { ReplyTarget.ExpenseReply(it) }
                ?: reminderReply(reminders.context(user, messageId))

        private suspend fun topicReply(
            user: CoreUser,
            messageId: Long,
            previous: String?,
            expectations: TopicExpectations?,
        ): ReplyTarget.TopicReply? {
            val source = expectations?.source(user, messageId) ?: return null
            return ReplyTarget.TopicReply(previous?.takeIf { it == source }?.let { expectations.recent(user, it) })
        }

        private fun reminderReply(reference: ReplyReference): ReplyTarget =
            when {
                reference.unavailable != null -> ReplyTarget.Unavailable(reference.unavailable)
                reference.isMissing -> ReplyTarget.UnknownReply(reference)
                else -> ReplyTarget.ReminderReply(reference)
            }
    }
}

internal enum class DialogTopic { EXPENSE, REMINDER }

internal data class TurnTopics(
    val reply: DialogTopic?,
    val explicit: DialogTopic?,
    val continuation: DialogTopic?,
    val previous: DialogTopic?,
) {
    val current: DialogTopic? get() = reply ?: explicit ?: continuation
    val preferred: DialogTopic? get() = current ?: previous
}

internal fun explicitTopic(
    text: String,
    expenses: ExpenseFlow?,
): DialogTopic? {
    val expense = expenses?.isTopic(text) == true
    val reminder = ReminderRequests.isTopic(text)
    return when {
        ReminderRequests.isCommand(text) -> DialogTopic.REMINDER
        expense && reminder -> null
        expense -> DialogTopic.EXPENSE
        reminder || ReminderRequests.requestsCreation(text) && !ReminderRequests.isTimeAnswer(text) -> DialogTopic.REMINDER
        else -> null
    }
}

internal enum class TopicAnswer(
    val expenseScope: String? = null,
) {
    EXPENSES("all"),
    ARCHIVE("archive"),
    REMINDERS,
    CANCEL,
    ;

    companion object {
        private val spaces = Regex("[\\s\\p{Z}]+")

        fun parse(text: String): TopicAnswer? =
            when (
                text
                    .lowercase()
                    .replace('ё', 'е')
                    .replace(spaces, " ")
                    .trim()
                    .trimEnd { it.isWhitespace() || it in ".,!?…;:" }
            ) {
                "счета", "все счета", "общие счета", "про счета" -> EXPENSES
                "архив", "только архив", "архивные счета" -> ARCHIVE
                "напоминания", "все напоминания", "про напоминания" -> REMINDERS
                "отмена", "не надо", "передумала", "передумал", "/cancel" -> CANCEL
                else -> null
            }
    }
}
