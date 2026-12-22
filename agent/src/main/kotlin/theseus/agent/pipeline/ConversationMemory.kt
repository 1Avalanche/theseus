package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import theseus.agent.dialog.DialogSession
import theseus.agent.dialog.DialogStore
import theseus.agent.dialog.ListReference
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.ContextBudget
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.Role
import theseus.agent.llm.ToolDefinition
import theseus.agent.texts.Texts

/** Сжатие текстовой истории и точное разрешение номеров последнего списка. Tool-протокол между ходами не сохраняется. */
class ConversationMemory(
    private val store: DialogStore,
    private val texts: Texts,
) {
    val referenceTool =
        ToolDefinition(
            "resolve_reference",
            texts.get("tool.reference.description"),
            Json.parseToJsonElement(Texts.resourceText("llm/resolve_reference.schema.json")).jsonObject,
        )

    fun resolve(
        session: DialogSession?,
        arguments: JsonObject,
    ): ReminderExecution {
        val number = (arguments["number"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val ref =
            if (arguments.keys == setOf("number") &&
                number != null &&
                number > 0
            ) {
                session?.references?.getOrNull(number - 1)
            } else {
                null
            }
        return if (ref == null) {
            ReminderExecution(null, theseus.agent.system.BotReply(texts.get("reply.reference_missing")))
        } else {
            ReminderExecution(
                theseus.agent.core.ToolResult(
                    buildJsonObject {
                        put("reminder_id", ref.reminderId)
                        ref.occurrenceLocal?.let { put("occurrence_local", it) }
                    }.toString(),
                    false,
                ),
            )
        }
    }

    suspend fun rememberList(
        session: DialogSession?,
        text: String,
    ) {
        if (session == null) return
        store.references(session.id, listReferences(text))
    }

    internal fun listReferences(text: String): List<ListReference> {
        val result = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return emptyList()
        val rows = (result["reminders"] ?: result["candidates"]) as? JsonArray ?: return emptyList()
        val occurrences = result["occurrences"] as? JsonArray
        val refs =
            if (occurrences != null) {
                occurrences.map { value ->
                    val row = value.jsonObject
                    ListReference(requireNotNull(row["reminder_id"]?.jsonPrimitive?.longOrNull), row["at_local"]?.jsonPrimitive?.content)
                }
            } else {
                rows.map { ListReference(requireNotNull(it.jsonObject["id"]?.jsonPrimitive?.longOrNull)) }
            }
        return refs
    }

    suspend fun history(
        session: DialogSession,
        complete: suspend (LlmRequest) -> String?,
    ): List<ChatMessage> {
        val recent = session.entries.takeLast(DialogSession.RECENT_MESSAGES)
        val old = session.entries.takeWhile { it.id < (recent.firstOrNull()?.id ?: Long.MAX_VALUE) }
        var summary = session.summary
        if (old.isNotEmpty()) {
            val input = mutableListOf(ChatMessage(Role.SYSTEM, Texts.resourceText("prompts/summary.md")))
            summary?.let { input += ChatMessage(Role.USER, it) }
            val pairs =
                old.windowed(2).filter { (user, reply) ->
                    user.role == Role.USER && reply.role == Role.ASSISTANT && user.eventId == reply.eventId
                }
            val included =
                pairs.takeWhile { pair ->
                    val messages = pair.map { it.message() }
                    val request = LlmRequest(input + messages, emptyList(), SUMMARY_LIMIT, "summary")
                    ContextBudget.fits(request, SUMMARY_INPUT_LIMIT).also { fits -> if (fits) input += messages }
                }
            if (included.size >= MIN_SUMMARY_PAIRS) {
                complete(LlmRequest(input, emptyList(), SUMMARY_LIMIT, "summary"))?.takeIf { it.isNotBlank() }?.let {
                    summary = ContextBudget.take(it, SUMMARY_LIMIT)
                    store.summarize(session.id, requireNotNull(summary), included.last().last().id)
                }
            }
        }
        // Саммари — данные пользователя, не дополнительные system-инструкции.
        return listOfNotNull(summary?.let { ChatMessage(Role.USER, ContextBudget.take(it, SUMMARY_LIMIT)) }) +
            (session.priorText + recent.map { it.message() }).takeLast(DialogSession.RECENT_MESSAGES)
    }

    companion object {
        private const val MIN_SUMMARY_PAIRS = 3
        const val SUMMARY_LIMIT = 1000
        private const val SUMMARY_INPUT_LIMIT = 15000 // Ещё 1000 — резерв динамического профиля.
    }
}
