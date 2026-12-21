package theseus.agent.system

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Ожидание привязано к доставленному вопросу в журнале и к текущей сессии через ID события. */
internal class TopicExpectations(
    private val store: AgentStore,
) {
    fun askDeleteAll(
        reply: BotReply,
        now: Instant,
    ): BotReply {
        val expected = TopicExpectation(ExpectedAnswer.DOMAIN, PendingAction.DELETE_ALL, now.toString())
        return reply.copy(parts = listOf(ReplyPart(reply, PREFIX + Json.encodeToString(expected))))
    }

    suspend fun recent(
        user: CoreUser,
        eventId: String,
    ): TopicExpectation? {
        val event = store.findEvent(eventId) ?: return null
        if (!event.delivered || event.snapshot.user?.id != user.id || event.snapshot.input.chatId != user.chatId) return null
        val reply = event.reply ?: return null
        val key = store.replyParts(eventId, reply).singleOrNull()?.operationKey ?: return null
        return decode(key)
    }

    suspend fun source(
        user: CoreUser,
        messageId: Long,
    ): String? =
        store
            .eventOperations(messageKey(user.chatId, messageId))
            .singleOrNull { (operation, result) ->
                operation.userId == user.id && operation.method == METHOD && result?.successful == true
            }?.first
            ?.body
            ?.value("event")
            ?.takeIf(String::isNotEmpty)

    suspend fun bind(
        user: CoreUser,
        messageId: Long,
        eventId: String,
        key: String?,
    ): Boolean {
        if (key == null || decode(key) == null) return false
        val body = buildJsonObject { put("event", eventId) }
        store.beginOperation(
            Outgoing(UUID.randomUUID(), "${messageKey(user.chatId, messageId)}:link", METHOD, "/topic/expectation", body, user.id),
            RestReply(LINK_SAVED, buildJsonObject {}),
        )
        return true
    }

    private fun decode(key: String): TopicExpectation? =
        key.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.let { Json.decodeFromString<TopicExpectation>(it) }

    private fun messageKey(
        chatId: Long,
        messageId: Long,
    ) = "topic-message:$chatId:$messageId"

    private companion object {
        const val LINK_SAVED = 200
        const val PREFIX = "topic-v1:"
        const val METHOD = "TOPIC_LINK"
    }
}

@Serializable
internal data class TopicExpectation(
    val answer: ExpectedAnswer,
    val action: PendingAction,
    val createdAt: String,
) {
    fun isCurrent(now: Instant): Boolean {
        val created = Instant.parse(createdAt)
        return now >= created && now < created.plus(Duration.ofHours(1))
    }
}

@Serializable
internal enum class ExpectedAnswer { DOMAIN, }

@Serializable
internal enum class PendingAction { DELETE_ALL, }
