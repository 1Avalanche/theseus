package theseus.agent.system

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import theseus.agent.dialog.DialogStore
import theseus.agent.dialog.ListReference
import theseus.agent.dialog.ReminderReplyTarget
import java.time.Clock
import java.time.ZoneId
import java.util.UUID

/** Привязывает фактически отправленный ответ к единственной подтверждённой цели из журнала MCP. */
@Suppress("ReturnCount") // Неполные и неоднозначные данные отбрасываются до записи ссылки.
class ReminderReplyLinks(
    private val store: AgentStore,
    private val dialogs: DialogStore,
    private val clock: Clock,
) {
    suspend fun sent(
        eventId: String,
        chatId: Long,
        messageId: Long,
        reply: BotReply,
        operationKey: String? = null,
    ) {
        if (reply.buttons.isNotEmpty() || reply.text.isBlank()) return
        val event = store.findEvent(eventId) ?: return
        val user = event.snapshot.user?.takeIf { ownsMessage(event, chatId) } ?: return
        if (TopicExpectations(store).bind(user, messageId, eventId, operationKey)) return
        val now = clock.instant()
        val callback = event.snapshot.input.callback
        if (callback?.startsWith("snz:") == true) {
            snoozeTarget(user.id, eventId)?.let {
                dialogs.rememberReplyList(user.id, messageId, listOf(it), now)
            }
            return
        }
        val source = source(event, user.id) ?: return
        val operations = store.eventOperations(source).filter { operationKey == null || it.first.eventKey == operationKey }
        val target = resolvedTarget(user.id, operations, reply.text)
        if (target != null) {
            dialogs.rememberReply(user.id, messageId, target, now)
        } else {
            view(user.id, operations, reply.text)?.get("references")?.let {
                val items = Json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(ListReference.serializer()), it)
                if (items.isNotEmpty()) dialogs.rememberReplyList(user.id, messageId, items, now)
            }
        }
    }

    private fun ownsMessage(
        event: StoredEvent,
        chatId: Long,
    ): Boolean = event.snapshot.user?.chatId == chatId && event.snapshot.input.chatId == chatId

    private suspend fun snoozeTarget(
        userId: Long,
        eventId: String,
    ): ListReference? {
        val (operation, result) = store.eventOperations(eventId).singleOrNull() ?: return null
        if (operation.userId != userId || operation.method != "POST" || result?.successful != true) return null
        val id = (result.body["reminder_id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        return id?.takeIf { it > 0 }?.let(::ListReference)
    }

    private fun resolvedTarget(
        userId: Long,
        operations: List<Pair<Outgoing, RestReply?>>,
        replyText: String,
    ): ReminderReplyTarget? {
        if (operations.any { it.first.method == "CONFIRM" }) return null
        val calls = operations.filter { it.first.method == "MCP" }
        if (calls.isEmpty()) return view(userId, operations, replyText)?.let(::target)
        val targets =
            calls
                .map { (operation, result) ->
                    if (operation.userId != userId || operation.path !in TARGET_TOOLS || result?.successful != true) return null
                    if (result.body.value("status") !in SUCCESS_STATUSES) return null
                    target(result.body) ?: return null
                }.distinct()
        return targets.singleOrNull()
    }

    private fun view(
        userId: Long,
        operations: List<Pair<Outgoing, RestReply?>>,
        text: String,
    ): JsonObject? {
        val (operation, result) =
            operations
                .filterNot { (op, _) -> op.method == "POST" && op.path == "/usage" && op.userId == userId }
                .singleOrNull() ?: return null
        return result?.body?.takeIf {
            operation.method == "REPLY_VIEW" && operation.userId == userId && result.successful && it.value("reply_text") == text
        }
    }

    private suspend fun source(
        event: StoredEvent,
        userId: Long,
    ): String? {
        val callback = event.snapshot.input.callback ?: return event.snapshot.input.id
        if (!callback.startsWith("rem:yes:")) return null
        val id = runCatching { UUID.fromString(callback.removePrefix("rem:yes:")) }.getOrNull() ?: return null
        val (card, result) = store.findOperation(id) ?: return null
        if (card.method != "CONFIRM" || card.userId != userId || result?.body?.value("resolution") != "CONFIRMED") return null
        return "confirmation:$id"
    }

    private fun target(result: JsonObject): ReminderReplyTarget? {
        val reminder = result["reminder"] as? JsonObject ?: return null
        val id = (reminder["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: return null
        val kind = (reminder["kind"] as? JsonPrimitive)?.contentOrNull ?: return null
        val timezone = (reminder["timezone"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (kind !in setOf("one_time", "recurring") || runCatching { ZoneId.of(timezone) }.isFailure) return null
        return ReminderReplyTarget(id, kind, timezone)
    }

    companion object {
        private val TARGET_TOOLS = setOf("create_reminder", "update_reminder", "snooze_reminder", "pause_reminder", "resume_reminder")
        private val SUCCESS_STATUSES = setOf("created", "updated", "snoozed", "paused", "resumed")
    }
}
