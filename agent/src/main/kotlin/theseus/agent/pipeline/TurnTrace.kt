package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import theseus.agent.llm.LlmException
import theseus.agent.llm.ToolCall
import theseus.agent.system.value
import java.util.UUID

/** Трасса хода: только технические этапы и разрешённые имена, без текстов и аргументов модели. */
internal class TurnTrace(
    private val emit: (String) -> Unit = { LoggerFactory.getLogger(TurnTrace::class.java).info(it) },
) {
    private val id = UUID.randomUUID()
    private var stage = "access"
    private var tool = "none"

    fun started(userId: Long) {
        emit("Диалог: trace_id=$id, user_id=$userId, stage=start")
    }

    fun mark(value: String) {
        stage = value
    }

    fun context(
        target: ReplyTarget,
        recentExpense: Boolean,
    ) {
        val source =
            when (target) {
                ReplyTarget.NoReply -> if (recentExpense) "recent_expense" else "message"
                is ReplyTarget.ExpenseReply -> "expense_reply"
                is ReplyTarget.ReminderReply -> "reminder_reply"
                is ReplyTarget.TopicReply -> "topic_reply"
                is ReplyTarget.UnknownReply -> "unknown_reply"
                is ReplyTarget.Unavailable -> "unavailable"
            }
        emit("Диалог: trace_id=$id, stage=context, source=$source")
    }

    fun toolSet(
        expenses: Boolean,
        reminders: Boolean,
    ) {
        val set =
            when {
                expenses && reminders -> "combined"
                expenses -> "expense"
                reminders -> "reminder"
                else -> "dialogue"
            }
        emit("Диалог: trace_id=$id, stage=context_tools, set=$set")
    }

    fun model(
        role: String,
        messages: Int,
    ) {
        stage = "llm"
        emit("Диалог: trace_id=$id, stage=$stage, role=${if (role == "summary") "summary" else "main"}, messages=$messages")
    }

    fun selected(
        call: ToolCall,
        topic: String?,
        expenseAction: String? = null,
    ) {
        executing(call)
        val action = expenseAction?.let { ", action=$it" }.orEmpty()
        emit("Диалог: trace_id=$id, stage=$stage, tool=$tool, topic=${topic ?: "none"}$action")
    }

    fun executing(call: ToolCall) {
        tool = call.name.takeIf { it in TOOLS } ?: "unknown"
        stage = "tool"
    }

    fun stopped(reason: String) {
        emit("Диалог: trace_id=$id, stage=$stage, tool=$tool, reason=$reason")
    }

    fun rejected(
        call: ToolCall,
        reason: String,
    ) {
        executing(call)
        emit("Диалог: trace_id=$id, stage=tool_rejected, tool=$tool, reason=$reason")
    }

    fun outcome(
        execution: ReminderExecution,
        index: Int = 1,
    ) {
        val result = execution.result
        val error =
            result?.takeIf { it.isError }?.let {
                val data = runCatching { Json.parseToJsonElement(it.text).jsonObject }.getOrNull()
                (data?.get("error") as? JsonObject)?.value("code")
            }
        val code = error?.takeIf { it in ERRORS }
        val state =
            when {
                execution.reply?.buttons?.isNotEmpty() == true -> "confirmation"
                result?.isError == true -> code ?: "error"
                result != null -> "ok"
                else -> "reply"
            }
        emit("Диалог: trace_id=$id, stage=tool_result, tool=$tool, call=$index, result=$state")
    }

    fun failed(error: Exception) {
        // Throwable/message не передаются логгеру: они могут содержать ответ провайдера или пользовательский ввод.
        val origin = error.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: "unknown"
        val provider = (error as? LlmException)?.let { ", llm_reason=${it.reason}, http_status=${it.httpStatus ?: "none"}" }.orEmpty()
        emit("Диалог: trace_id=$id, stage=$stage, tool=$tool, error=${error.javaClass.simpleName}, origin=$origin$provider")
    }

    companion object {
        private val ERRORS =
            setOf("invalid_arguments", "invalid_when", "invalid_date", "invalid_time", "time_in_past", "not_found", "confirmation_stale")
        private val TOOLS =
            setOf(
                "assistant_reply",
                "resolve_reference",
                "create_reminder",
                "list_reminders",
                "find_reminders",
                "get_reminder",
                "update_reminder",
                "delete_reminder",
                "snooze_reminder",
                "pause_reminder",
                "resume_reminder",
                "expense_intent",
            )
    }
}
