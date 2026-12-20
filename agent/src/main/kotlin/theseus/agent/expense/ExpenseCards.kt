package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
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
import java.time.Instant
import java.util.UUID

private const val LINK_PREFIX = "expense:"
private const val LOCAL_METHOD = "EXPENSE_LOCAL"
private const val STORED = 200
private const val SUBMITTED = 202
private const val SERVER_ERROR = 500
private const val SUBMISSION_PATH = "/expense/submission"

/** Черновики, подтверждения и ссылки на отправленные карточки используют зашифрованный журнал. */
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

    suspend fun cancelled(
        user: CoreUser,
        token: UUID,
        set: Boolean = false,
    ): Boolean {
        val key = "expense:$token"
        if (set) {
            store.beginOperation(
                Outgoing(UUID.randomUUID(), "$key:cancel", LOCAL_METHOD, "/expense/cancel", JsonObject(emptyMap()), user.id),
                RestReply(STORED, JsonObject(emptyMap())),
            )
        }
        return store.eventOperations(key).any { it.first.eventKey == "$key:cancel" }
    }

    suspend fun submitted(token: UUID): Boolean = store.eventOperations("expense:$token").any { it.first.path == SUBMISSION_PATH }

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
    ) {
        if (key == null || !key.startsWith(LINK_PREFIX)) return
        val link = Json.parseToJsonElement(key.removePrefix(LINK_PREFIX)) as JsonObject
        store.beginOperation(
            Outgoing(UUID.randomUUID(), "expense-message:$chatId:$message:link", LOCAL_METHOD, "/expense/link", link, userId),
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
                it.first.userId == user.id && it.first.path == "/expense/link"
            }?.first
            ?.body
            ?.let { Json.decodeFromJsonElement(ExpenseLink.serializer(), it) }

    fun cancel(accept: Button): Button = Button(render.text("button.cancel"), accept.data.replaceFirst("ex:y:", "ex:n:"))
}

internal suspend fun AgentStore.expenseDraft(
    user: CoreUser,
    eventId: String,
): ExpenseLink? {
    val event = findEvent(eventId)?.takeIf { it.snapshot.user?.id == user.id && it.delivered } ?: return null
    val reply = event.reply ?: return null
    val key = replyParts(eventId, reply).singleOrNull()?.operationKey ?: return null
    if (!key.startsWith(LINK_PREFIX)) return null
    return Json.decodeFromString<ExpenseLink>(key.removePrefix(LINK_PREFIX)).takeIf { it.draft != null }
}

internal fun wholeEntries(
    lines: List<String>,
    limit: Int = 4000,
): List<String> =
    buildList {
        val current = StringBuilder()
        for (line in lines) {
            if (current.isNotEmpty() && current.length + line.length + 1 > limit) {
                add(current.toString())
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line)
        }
        if (current.isNotEmpty()) add(current.toString())
    }
