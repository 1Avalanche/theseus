package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.system.AgentStore
import theseus.agent.system.BotReply
import theseus.agent.system.Button
import theseus.agent.system.Outgoing
import theseus.agent.system.ReplyPart
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.replyParts
import theseus.agent.telegram.telegramChunks
import java.time.Instant
import java.util.UUID

private const val OLD_LINK_PREFIX = "expense:"
private const val LINK_PREFIX = "expense-v2:"
private const val LOCAL_METHOD = "EXPENSE_LOCAL"
private const val STORED = 200
private const val SUBMITTED = 202
private const val SERVER_ERROR = 500
private const val SUBMISSION_PATH = "/expense/submission"

internal enum class ExpenseCardState {
    OPEN,
    CANCELLED,
    APPLYING,
    REPLAY,
    PROCESSED,
}

/** Черновики, подтверждения и ссылки на отправленные карточки используют зашифрованный журнал. */
@Suppress("TooManyFunctions")
internal class ExpenseCards(
    private val store: AgentStore,
    private val render: ExpenseRender,
) {
    suspend fun button(
        user: CoreUser,
        key: String,
        label: String,
        mode: String,
        request: JsonObject,
        now: Instant,
    ): Button {
        val payload =
            buildJsonObject {
                put("mode", mode)
                put("request", request)
                put("at", now.toString())
            }
        val (operation, _) =
            store.beginOperation(
                Outgoing(UUID.randomUUID(), key, LOCAL_METHOD, "/expense/card", payload, user.id),
                RestReply(STORED, JsonObject(emptyMap())),
            )
        return Button(label, "ex:y:${operation.id}")
    }

    suspend fun card(
        user: CoreUser,
        token: UUID,
    ): JsonObject? =
        store
            .findOperation(token)
            ?.first
            ?.takeIf {
                it.userId == user.id && it.method == LOCAL_METHOD && it.path == "/expense/card"
            }?.body

    suspend fun cancelOperation(
        user: CoreUser,
        token: UUID,
        event: String,
    ) {
        val body = buildJsonObject { put("event", event) }
        store.beginOperation(
            Outgoing(UUID.randomUUID(), "expense:$token:cancel", LOCAL_METHOD, "/expense/cancel", body, user.id),
            RestReply(STORED, JsonObject(emptyMap())),
        )
    }

    suspend fun state(
        token: UUID,
        event: String,
    ): ExpenseCardState {
        val operations = store.eventOperations("expense:$token")
        val cancellation = operations.singleOrNull { it.first.path == "/expense/cancel" }?.first
        if (cancellation != null) {
            return if (cancellation.body.string("event") == event) ExpenseCardState.CANCELLED else ExpenseCardState.PROCESSED
        }
        val submission = operations.singleOrNull { it.first.path == SUBMISSION_PATH }?.second ?: return ExpenseCardState.OPEN
        val source =
            operations
                .singleOrNull { it.first.path == "/expense/source" }
                ?.first
                ?.body
                ?.string("event")
        return when {
            submission.status == SUBMITTED -> ExpenseCardState.APPLYING
            source == event -> ExpenseCardState.REPLAY
            else -> ExpenseCardState.PROCESSED
        }
    }

    suspend fun recordSource(
        user: CoreUser,
        token: UUID,
        event: String,
    ) {
        val body = buildJsonObject { put("event", event) }
        store.beginOperation(
            Outgoing(UUID.randomUUID(), "expense:$token:source", LOCAL_METHOD, "/expense/source", body, user.id),
            RestReply(STORED, JsonObject(emptyMap())),
        )
    }

    suspend fun submittedMonthly(event: String): Boolean =
        store.eventOperations(event).any { it.first.eventKey == "$event:monthly" && it.first.path == SUBMISSION_PATH }

    suspend fun submit(
        user: CoreUser,
        event: String,
        request: JsonObject,
        core: SystemCore,
    ): Pair<RestReply, Boolean> {
        // Старая версия не должна пытаться отправить расходы своим общим восстановителем REST.
        val (operation, saved) =
            store.beginOperation(
                Outgoing(UUID.randomUUID(), event, LOCAL_METHOD, SUBMISSION_PATH, request, user.id),
                RestReply(SUBMITTED, JsonObject(emptyMap())),
            )
        if (saved != null && saved.status != SUBMITTED) return saved to true
        val result = core.request("POST", "/expenses/${user.id}", operation.body, operation.id)
        if (result.status >= SERVER_ERROR) throw IllegalStateException("Запись расходов временно недоступна")
        store.finishOperation(operation.id, result)
        return result to false
    }

    fun linked(
        reply: BotReply,
        link: ExpenseLink,
    ): BotReply = reply.copy(parts = listOf(ReplyPart(reply, LINK_PREFIX + Json.encodeToString(link))))

    fun linkedJournal(
        lines: List<String>,
        buttons: List<List<Button>>,
        link: ExpenseLink,
    ): BotReply {
        val grouped = wholeEntries(lines)
        val reference = LINK_PREFIX + Json.encodeToString(link)
        val parts =
            grouped.mapIndexed { index, text ->
                ReplyPart(BotReply(text, if (index == grouped.lastIndex) buttons else emptyList()), reference)
            }
        return BotReply(grouped.joinToString("\n"), buttons, parts = parts)
    }

    suspend fun sent(
        userId: Long,
        chatId: Long,
        message: Long,
        key: String?,
        event: String?,
    ) {
        val payload = key?.let(::expenseLinkPayload) ?: return
        val decoded = Json.parseToJsonElement(payload) as JsonObject
        val link = if (key.startsWith(LINK_PREFIX)) decoded.with("_event", event) else decoded
        val path = if (key.startsWith(LINK_PREFIX)) "/expense/link/v2" else "/expense/link"
        store.beginOperation(
            Outgoing(UUID.randomUUID(), "expense-message:$chatId:$message:link", LOCAL_METHOD, path, link, userId),
            RestReply(STORED, JsonObject(emptyMap())),
        )
    }

    suspend fun link(
        user: CoreUser,
        message: Long,
    ): ExpenseLink? =
        store
            .eventOperations("expense-message:${user.chatId}:$message")
            .singleOrNull {
                it.first.userId == user.id && it.first.path in setOf("/expense/link", "/expense/link/v2")
            }?.first
            ?.body
            ?.let { payload ->
                val source = payload.string("_event")
                if (source != null && store.deliveredExpenseEvent(user, source) == null) {
                    null
                } else {
                    val link = expenseJson.decodeFromJsonElement(ExpenseLink.serializer(), payload)
                    val token = link.confirmation ?: return link
                    val applied =
                        store.eventOperations("expense:$token").singleOrNull {
                            it.first.eventKey == "expense:$token:apply" &&
                                it.first.userId == user.id &&
                                it.first.body.number("account") == link.account &&
                                it.second?.status == STORED
                        } ?: return link
                    val result = requireNotNull(applied.second).body
                    link.copy(
                        account = result.obj("account").number("id") ?: link.account,
                        entries = applied.first.body.appliedEntries(result),
                        source = null,
                        expected = null,
                        view = "receipt",
                    )
                }
            }

    fun cancel(accept: Button): Button = Button(render.text("button.cancel"), accept.data.replaceFirst("ex:y:", "ex:n:"))
}

internal suspend fun AgentStore.expenseContext(
    user: CoreUser,
    eventId: String,
): ExpenseLink? {
    val event = deliveredExpenseEvent(user, eventId) ?: return null
    val reply = event.reply ?: return null
    val key = replyParts(eventId, reply).map { it.operationKey }.distinct().singleOrNull() ?: return null
    val payload = expenseLinkPayload(key) ?: return null
    return expenseJson.decodeFromString<ExpenseLink>(payload)
}

private suspend fun AgentStore.deliveredExpenseEvent(
    user: CoreUser,
    eventId: String,
) = findEvent(eventId)?.takeIf {
    it.snapshot.user?.id == user.id && it.snapshot.input.chatId == user.chatId && it.delivered
}

internal fun expenseLinkPayload(key: String): String? =
    when {
        key.startsWith(LINK_PREFIX) -> key.removePrefix(LINK_PREFIX)
        key.startsWith(OLD_LINK_PREFIX) -> key.removePrefix(OLD_LINK_PREFIX)
        else -> null
    }

/** Связь строится только по квитанции подтверждённой операции. */
internal fun JsonObject.appliedEntries(result: JsonObject): List<EntryLink> {
    val action = if (rows("initial_purchases").isNotEmpty()) "purchase" else string("action") ?: return emptyList()
    return when (action) {
        "purchase", "repayment" ->
            (result["applied"] as? kotlinx.serialization.json.JsonArray).orEmpty().map {
                EntryLink(action, it.jsonPrimitive.long)
            }
        "edit_purchase", "edit_repayment" -> listOf(EntryLink(action.removePrefix("edit_"), requiredNumber("entry")))
        else -> emptyList()
    }
}

internal fun wholeEntries(
    lines: List<String>,
    limit: Int = 4000,
): List<String> =
    buildList {
        val current = StringBuilder()
        for (line in lines.flatMap { telegramChunks(it, limit).ifEmpty { listOf("") } }) {
            if (current.isNotEmpty() && current.length + line.length + 1 > limit) {
                add(current.toString())
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line)
        }
        if (current.isNotEmpty()) add(current.toString())
    }
