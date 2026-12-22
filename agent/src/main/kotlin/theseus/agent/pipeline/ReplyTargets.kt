package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolResult
import theseus.agent.dialog.DialogStore
import theseus.agent.dialog.ListReference
import theseus.agent.llm.ToolCall
import theseus.agent.system.SystemCore
import theseus.agent.system.value
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.ZoneId

/** Восстанавливает цель по сообщению Telegram и загружает её актуальное состояние. */
internal class ReplyTargets(
    private val core: CoreClient,
    private val dialogs: DialogStore?,
    private val systemCore: SystemCore?,
    private val renderer: ReplyRenderer,
    private val texts: Texts,
    private val clock: Clock,
) {
    suspend fun context(
        user: CoreUser,
        messageId: Long,
    ): ReplyReference {
        val now = clock.instant()
        val target = dialogs?.replyTarget(user.id, messageId, now)
        if (target != null) {
            return load(user, ListReference(target.reminderId))
        }
        val items = dialogs?.replyList(user.id, messageId, now)
        if (!items.isNullOrEmpty()) {
            val single = items.singleOrNull()?.takeUnless { it.confirmationRequired }
            return single?.let { load(user, it) }
                ?: ReplyReference(null, texts.get("context.reply_list"), items = items)
        }
        val delivery = systemCore?.request("GET", "/deliveries/by-message?user_id=${user.id}&message_id=$messageId", null, null)
        if (delivery?.successful == true) {
            val id = delivery.body.numericId("reminder_id")
            if (id != null && id > 0) {
                return load(user, ListReference(id, delivery.body.value("occurrence_local").ifBlank { null }), true)
            }
        }
        return ReplyReference(null, texts.get("context.reply_missing"))
    }

    suspend fun load(
        user: CoreUser,
        target: ListReference,
        delivery: Boolean = false,
    ): ReplyReference {
        val result = core.callTool(user.id, "get_reminder", buildJsonObject { put("reminder_id", target.reminderId) })
        if (result.isError) {
            val error = (runCatching { Json.parseToJsonElement(result.text).jsonObject }.getOrNull()?.get("error") as? JsonObject)
            val reply = if (error?.value("code") == "not_found") texts.get("reply.reply_unavailable") else renderer.error(result.text)
            return ReplyReference(target.reminderId, "", unavailable = reply ?: texts.get("reply.failure"))
        }
        val data = Json.parseToJsonElement(result.text).jsonObject
        val reminder = data["reminder"] as? JsonObject ?: error("Некорректная карточка из core")
        if (reminder.value("status") == "deleted") {
            return ReplyReference(target.reminderId, "", unavailable = texts.get("reply.reply_unavailable"))
        }
        val recurring = reminder.value("kind") == "recurring"
        val context =
            buildJsonObject {
                put("reminder_id", target.reminderId)
                reminder.filterKeys { it in CARD_FIELDS }.forEach { (field, value) -> put(field, value) }
                if (recurring) {
                    data["next_occurrence_local"]?.let { put("next_occurrence_local", it) }
                    target.occurrenceLocal?.let { put("occurrence_local", it) }
                }
            }
        val key =
            when {
                delivery -> "context.reply"
                recurring -> "context.reply_message"
                else -> "context.reply_one_time"
            }
        val zone = ZoneId.of(requireNotNull(user.timezone))
        val view = requireNotNull(renderer.render("get_reminder", result.text, zone, clock.instant())) to result
        return ReplyReference(
            target.reminderId,
            texts.get(key, mapOf("target" to context.toString())),
            target.occurrenceLocal.takeIf { recurring },
            card = view,
            title = reminder.value("text"),
            recurring = recurring,
            activeOneTimeAt = reminder.activeOneTimeAt(),
        )
    }
}

internal data class ReplyReference(
    val id: Long?,
    val context: String,
    val occurrence: String? = null,
    val items: List<ListReference> = emptyList(),
    val card: Pair<String, ToolResult>? = null,
    val unavailable: String? = null,
    val title: String = "",
    val recurring: Boolean = false,
    val activeOneTimeAt: String? = null,
) {
    val isMissing: Boolean get() = id == null && items.isEmpty()

    /** Core сверит исходный момент с текущим расписанием при изменении. */
    fun withOneTimeMoveSource(call: ToolCall): ToolCall {
        val source = activeOneTimeAt
        if (source == null || call.name != "update_reminder") return call
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
        val matchingTarget = args?.numericId("reminder_id") == id && args?.value("scope") == "occurrence"
        val pureMove = args?.keys == setOf("reminder_id", "scope", "when") && args["when"] is JsonObject
        return if (args != null && matchingTarget && pureMove) {
            call.copy(argumentsJson = JsonObject(args + ("occurrence_local" to JsonPrimitive(source))).toString())
        } else {
            call
        }
    }

    fun hides(tool: String): Boolean =
        when (tool) {
            "create_reminder" -> true
            "get_reminder" -> card != null
            "list_reminders" -> isMissing
            "resolve_reference" -> items.isEmpty()
            "find_reminders" -> !isMissing
            in TARGET_CHANGES -> id == null
            else -> false
        }

    fun allows(
        call: ToolCall,
        question: String,
    ): Boolean = rejection(call, question) == null

    @Suppress("CyclomaticComplexMethod") // Ограничения проверяются до исполнения пакета.
    fun rejection(
        call: ToolCall,
        question: String,
    ): String? {
        if (call.name == "create_reminder") return "creation_in_reply"
        if (isMissing && call.name !in setOf("find_reminders", DialogReplies.TOOL_NAME)) return "unbound_target"
        if (call.name !in TARGET_CHANGES && (call.name != "get_reminder" || id == null)) return null
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return "invalid_arguments"
        return when {
            args.value("scope") in setOf("all", "selected") || "reminder_ids" in args -> "bulk_scope_blocked"
            id == null || args.numericId("reminder_id") != id -> "target_mismatch"
            hasConflictingTitle(question) -> "title_conflict"
            !allowsScope(call.name, args, question) -> "scope_conflict"
            else -> null
        }
    }

    private fun hasConflictingTitle(question: String): Boolean {
        if (title.isBlank()) return false
        val quoted = QUOTED_TITLE.findAll(question).map { it.groupValues[1].trim() }
        val named =
            MOVE_TITLE
                .find(question)
                ?.groupValues
                ?.get(1)
                ?.trim()
                ?.takeUnless { ORDINAL_NUMBER.matches(it) }
        return (quoted + listOfNotNull(named)).any { it.isNotBlank() && !title.contains(it, ignoreCase = true) }
    }

    private fun allowsScope(
        name: String,
        args: JsonObject,
        question: String,
    ): Boolean =
        when {
            recurring && args.value("scope") == "series" && SINGLE_REQUEST.containsMatchIn(question) -> false
            occurrence == null -> true
            args.value("scope") == "occurrence" -> args.value("occurrence_local") == occurrence
            args.value("scope") == "series" -> SERIES_REQUEST.containsMatchIn(question)
            recurring && name in setOf("pause_reminder", "resume_reminder") -> SERIES_REQUEST.containsMatchIn(question)
            else -> true
        }
}

private fun JsonObject.activeOneTimeAt(): String? =
    (get("schedule") as? JsonObject)?.value("at_local")?.takeIf {
        it.isNotBlank() && value("kind") == "one_time" && value("status") == "active"
    }

/** У потерянной привязки чтение разрешено по названному фрагменту цели. */
internal fun unboundReminderName(question: String): String? =
    QUOTED_TITLE.find(question)?.groupValues?.get(1)
        ?: MOVE_TITLE
            .find(question)
            ?.groupValues
            ?.get(1)
            ?.trim()
        ?: NAMED_REMINDER
            .matchEntire(question.trim())
            ?.groupValues
            ?.get(1)
            ?.trim()

private val NAMED_REMINDER = Regex("""(?iuU)(?:найди|покажи|удали|отмени|приостанови)\s+напоминание\s+(?:про\s+)?(.+)""")

internal val TARGET_CHANGES = setOf("update_reminder", "delete_reminder", "snooze_reminder", "pause_reminder", "resume_reminder")
private val SERIES_REQUEST =
    Regex("всю серию|всей серии|все срабатывания|измени расписание|кажд(ый|ую|ое)|по [а-яё]+(ам|ям)", RegexOption.IGNORE_CASE)
private val QUOTED_TITLE = Regex("[«\"]([^»\"]+)[»\"]")
private val MOVE_TITLE =
    Regex(
        """(?iU)^\s*(?:перенеси|отложи|передвинь)\s+(?:напоминание\s+(?:про\s+)?)?""" +
            """(?!(?:на|в|через|его|её|ее|это|мне|сегодня|завтра|только|всю|серию|пункт|напоминание|пожалуйста)\b)([\p{L} -]+?)\s+на\s+""",
    )
private val SINGLE_REQUEST = Regex("""(?iU)\b(?:только|один раз|это срабатывание|ближайшее|следующее|на этот раз)\b""")
private val EXPLICIT_NUMBER = Regex("""(?iU)(?:^\s*|\bпункт\p{L}*\s+|\bномер\s+|№\s*)([0-9]+)(?=[,.;](?!\d)|\s|$)""")
private val ORDINAL_NUMBER =
    Regex(
        """(?iU)(?:^\s*|\b(?:пункт\p{L}*|перенеси|отложи|удали|измени)\s+)""" +
            """(перв|втор|трет|четв[её]рт|пят)(?:ый|ой|ий|ую|ью|ое|ье|ого|ьего|ому|ьему)\b""",
    )
private val ORDINALS = mapOf("перв" to 1L, "втор" to 2L, "трет" to 3L, "четверт" to 4L, "четвёрт" to 4L, "пят" to 5L)

internal fun quotedNumber(question: String): Long? =
    EXPLICIT_NUMBER
        .find(question)
        ?.groupValues
        ?.get(1)
        ?.toLongOrNull()
        ?: ORDINAL_NUMBER
            .find(question)
            ?.groupValues
            ?.get(1)
            ?.lowercase()
            ?.let { ORDINALS[it] }

private val CARD_FIELDS = setOf("kind", "status", "text", "timezone", "schedule", "next_at_local", "snoozed_until_local")

internal fun JsonObject.numericId(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
