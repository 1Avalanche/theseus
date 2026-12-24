package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall

/** Частые однозначные запросы. Произвольные формулировки остаются в диалоге. */
internal object ReminderRequests {
    private val create = Regex("""(?iU)^\s*напомни(?:\s+мне)?\s+(.+?)\s+(послезавтра|завтра)(?:\s+(утром|дн[её]м|вечером))?[.!]?\s*$""")
    private val complexTitle =
        Regex(
            """(?iU)\b(?:и|или|кажд\p{L}*|ежедневно|еженедельно|сегодня|завтра|послезавтра|через|""" +
                """утром|вечером|потом|если|об этом|ещ[её] раз)\b|[\d,;«»"!?]""",
        )
    private val delete =
        Regex("""(?iU)\s*удали(?:\s+(?:это\s+напоминание|его|её|ее|это))?(?:\s+(вообще|навсегда|полностью|всю серию))?[.!]?\s*""")
    private val relative = Regex("""(?iU)\b(послезавтра|завтра)(?:\s+(утром|дн[её]м|вечером))?[.!]?\s*$""")
    private val relativeDates = mapOf("завтра" to 1, "tomorrow" to 1, "послезавтра" to 2)
    private val negatedDay = Regex("""(?iU)\bне\s*$""")

    private val reminderVerb = Regex("""(?iuU)\b(?:напомни(?:ть|те)?|напоминай(?:те)?|разбуди(?:те)?)\b""")
    private val reminderNoun = Regex("""(?iuU)\bнапоминани[а-я]+\b""")
    private val agendaQuestion =
        Regex("""(?iuU)\b(?:что(?:\s+(?:у\s+меня|запланировано))?|какие\s+планы|есть\s+что-нибудь)\s+(?:на|в)\s+""")
    private val schedule =
        Regex(
            """(?iuU)\b(?:сегодня|завтра|послезавтра|через|кажд\p{L}+|ежедневно|еженедельно|""" +
                """будням|выходн\p{L}+|недел\p{L}+|полдень|полночь|понедельник\p{L}*|вторник\p{L}*|среду|средам|четверг\p{L}*|""" +
                """пятниц\p{L}+|суббот\p{L}+|воскресень\p{L}+|\d{1,2}:\d{2}|в\s+\d{1,2})\b""",
        )
    private val createVerb = Regex("""(?iuU)\b(?:создай|поставь|добавь|запланируй)\b""")
    private val timeAnswer = Regex("""(?iuU)\s*(?:в\s+)?(?:\d{1,2}(?::\d{2})?|утром|дн[её]м|вечером)[.!]?\s*""")
    private val changeVerb =
        Regex(
            """(?iuU)\b(?:удали|сотри|измени|переименуй|перенеси|отложи|передвинь|сдвинь|отмени|приостанови|""" +
                """возобнови|пропусти|верни|не\s+напоминай|на\s+паузу|напомни\s+ещ[её]\s+раз)\b""",
        )

    fun isCommand(text: String): Boolean = reminderVerb.containsMatchIn(text)

    fun isTopic(text: String): Boolean = reminderNoun.containsMatchIn(text) || isAgendaQuestion(text)

    private fun isAgendaQuestion(text: String): Boolean =
        agendaQuestion.find(text)?.let { schedule.containsMatchIn(text.substring(it.range.last + 1)) } == true

    fun requestsCreation(text: String): Boolean =
        isCommand(text) ||
            createVerb.containsMatchIn(text) &&
            reminderNoun.containsMatchIn(text) ||
            !isAgendaQuestion(text) &&
            '?' !in text &&
            schedule.containsMatchIn(text)

    fun isTimeAnswer(text: String): Boolean = timeAnswer.matches(text)

    fun requestsChange(text: String): Boolean = changeVerb.containsMatchIn(text)

    fun create(text: String): ToolCall? {
        val match = create.matchEntire(text) ?: return null
        val title = match.groupValues[1].trim()
        if (complexTitle.containsMatchIn(title) || negatedDay.containsMatchIn(title)) return null
        val args =
            buildJsonObject {
                put("text", title.replaceFirstChar { it.titlecase() })
                putJsonObject("when") {
                    putJsonObject("after") { put("days", if (match.groupValues[2].equals("послезавтра", true)) 2 else 1) }
                    partOfDay(match.groupValues[3])?.let { put("part_of_day", it) }
                }
            }
        return ToolCall("direct", "create_reminder", args.toString())
    }

    fun normalizeRelativeDate(
        call: ToolCall,
        question: String,
    ): ToolCall {
        if (call.name !in dateTools) return call
        val phrase = relative.find(question) ?: return call
        if (negatedDay.containsMatchIn(question.substring(0, phrase.range.first))) return call
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return call
        val whenArgs = args["when"] as? JsonObject ?: return call
        if ("after" in whenArgs) return call
        val alias =
            (whenArgs["date"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.trim()
                ?.lowercase()
        val days = relativeDates[alias]?.takeIf { it == relativeDates[phrase.groupValues[1].lowercase()] } ?: return call
        val fixed =
            buildJsonObject {
                (whenArgs - "date").forEach { (key, value) -> put(key, value) }
                putJsonObject("after") { put("days", days) }
                if ("time" !in whenArgs && "part_of_day" !in whenArgs) {
                    partOfDay(phrase.groupValues[2])?.let { put("part_of_day", it) }
                }
            }
        return call.copy(argumentsJson = JsonObject(args + ("when" to fixed)).toString())
    }

    private fun partOfDay(text: String): String? =
        when (text.lowercase()) {
            "утром" -> "morning"
            "днем", "днём" -> "day"
            "вечером" -> "evening"
            else -> null
        }

    private val dateTools = setOf("create_reminder", "update_reminder", "snooze_reminder")

    fun deleteScope(text: String): String? =
        delete
            .matchEntire(text)
            ?.groupValues
            ?.get(1)
            ?.lowercase()

    fun delete(
        id: Long,
        recurring: Boolean,
    ): ToolCall =
        ToolCall(
            "direct",
            "delete_reminder",
            buildJsonObject {
                put("reminder_id", id)
                if (recurring) put("scope", "series")
            }.toString(),
        )
}

private val NAMED_DELETE = Regex("""(?iU)\s*удали\s+напоминание\s+про\s+([\p{L}\p{N}]+(?:\s+[\p{L}\p{N}]+)*)[.!]?\s*""")

internal fun namedDeleteQuery(text: String): String? = NAMED_DELETE.matchEntire(text)?.groupValues?.get(1)

/** История уточняет запрос. Ранее выполненная команда требует нового явного упоминания. */
internal class CreationGuard(
    private val question: String,
    history: List<theseus.agent.dialog.DialogEntry>,
    createdTemplate: String,
) {
    private val current = words(question)
    private val created =
        Regex(
            Regex.escape(createdTemplate.substringBefore("{text}")) +
                "(.+?)" + Regex.escape(createdTemplate.substringAfter("{text}").substringBefore("{when}")),
        )
    private val recentTitles =
        history
            .filter { it.role == Role.ASSISTANT }
            .flatMap { created.findAll(it.content).map { match -> words(match.groupValues[1]) }.toList() }
            .filter(String::isNotBlank)

    fun rejection(calls: List<ToolCall>): String? {
        val creates = calls.filter { it.name == "create_reminder" }
        val titles =
            creates.map { call ->
                val value = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject["text"] }.getOrNull()
                (value as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?.let(::words)
                    .orEmpty()
            }
        if (titles.any { it in recentTitles && !mentions(it) }) return "previous_creation"
        if (titles.size <= 1) return null
        val grounded = titles.all { it.isNotBlank() && mentions(it) } && titles.distinct().size == titles.size
        val batch =
            batchRequest
                .matchEntire(question)
                ?.groupValues
                ?.get(1)
                ?.lowercase()
                ?.let(counts::get)
        return if (creates.size == calls.size && (grounded || batch == titles.size)) null else "ambiguous_creation_batch"
    }

    private fun mentions(title: String): Boolean = " $title " in " $current "

    private companion object {
        val batchRequest = Regex("""(?iU)\s*(?:создай|поставь|добавь)\s+(2|3|4|5|6|два|три|четыре|пять|шесть)\s+напоминани[яй][.!]?\s*""")
        val counts =
            mapOf(
                "2" to 2,
                "3" to 3,
                "4" to 4,
                "5" to 5,
                "6" to 6,
                "два" to 2,
                "три" to 3,
                "четыре" to 4,
                "пять" to 5,
                "шесть" to 6,
            )
        val word = Regex("""[\p{L}\p{N}]+""")

        fun words(text: String): String = word.findAll(text.lowercase().replace('ё', 'е')).joinToString(" ") { it.value }
    }
}
