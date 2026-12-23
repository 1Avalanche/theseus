package theseus.agent.system

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

@Serializable
data class ReplyPart(
    val reply: BotReply,
    val operationKey: String? = null,
    @Transient val html: String? = null,
)

internal fun combineReminderReplies(parts: List<ReplyPart>): BotReply {
    val combined = BotReply(parts.joinToString("\n") { it.reply.text }, parts.flatMap { it.reply.buttons })
    return if (parts.size > 1 && combined.buttons.isNotEmpty()) combined.copy(parts = parts) else combined
}

// Снимок BotReply сохраняет прежний формат для отката. Части хранятся в завершённой операции того же события.
suspend fun AgentStore.finishWithParts(
    eventId: String,
    reply: BotReply,
) {
    if (reply.parts.isNotEmpty()) {
        val userId = requireNotNull(findEvent(eventId)?.snapshot?.user).id
        val data =
            JsonObject(
                buildMap {
                    put("parts", Json.encodeToJsonElement(ListSerializer(ReplyPart.serializer()), reply.parts))
                    if (reply.parts.any { it.html != null }) {
                        put("html", JsonArray(reply.parts.map { it.html?.let(::JsonPrimitive) ?: JsonNull }))
                    }
                },
            )
        beginOperation(
            Outgoing(UUID.randomUUID(), "$eventId:reply-parts", "REPLY_PARTS", "/reply-parts", JsonObject(emptyMap()), userId),
            RestReply(REPLY_PARTS_SAVED, data),
        )
    }
    finishEvent(eventId, reply)
}

private const val REPLY_PARTS_SAVED = 200

suspend fun AgentStore.replyParts(
    eventId: String,
    reply: BotReply,
): List<ReplyPart> {
    if (reply.parts.isNotEmpty()) return reply.parts
    val saved =
        eventOperations(eventId)
            .singleOrNull { it.first.eventKey == "$eventId:reply-parts" }
            ?.second
            ?.body
    val html = saved?.get("html") as? JsonArray
    val parts =
        saved?.get("parts")?.let { encoded ->
            Json.decodeFromJsonElement(ListSerializer(ReplyPart.serializer()), encoded).mapIndexed { index, part ->
                part.copy(html = (html?.getOrNull(index) as? JsonPrimitive)?.contentOrNull)
            }
        }
    val combined = parts?.let(::combineReminderReplies)
    return if (combined?.text == reply.text && combined.buttons == reply.buttons) parts else listOf(ReplyPart(reply))
}
