package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import theseus.agent.llm.ToolCall
import theseus.agent.system.ReminderDateDraft
import theseus.agent.texts.Texts
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** После полуночи календарный и подразумеваемый день могут отличаться на сутки. */
internal object NightReminderDates {
    @Suppress("MagicNumber") // Ночное окно включает всю минуту 05:30.
    private val end = LocalTime.of(5, 31)
    private val calendarDate =
        Regex(
            """(?iU)\b(?:\d{4}-\d{1,2}-\d{1,2}|\d{1,2}[./](?:0?[1-9]|1[0-2])(?:[./]\d{2,4})?|""" +
                """\d{1,2}(?:-го|-е|\s*числа)|(?:январ|феврал|март|апрел|ма[йяе]|июн|июл|август|сентябр|""" +
                """октябр|ноябр|декабр)\p{L}*|понедельник|вторник|сред[уы]|четверг|пятниц[уы]|суббот[уы]|воскресенье)\b""",
        )
    private val interval =
        Regex(
            """(?iU)\bчерез\s+(?:(?:[\d.,]+|\p{L}+)\s+){0,3}(?:полчаса|полдня|час\p{L}*|минут\p{L}*|""" +
                """секунд\p{L}*|день|дня|дней|сутки|суток|недел\p{L}*|месяц\p{L}*|год\p{L}*|лет)\b""",
        )
    private val dayAfterTomorrow = Regex("""(?iU)\bпослезавтра\b""")
    private val dottedClock = Regex("""(?iU)\bв\s+(\d{1,2})\.(\d{2})\b""")
    private val relativeDay = Regex("""(?iU)(?:сегодня|завтра|послезавтра)""")
    private val number = Regex("""(?iU)0?([1-9]|[12]\d|3[01])(?:-го|-е|\s*числа)?""")
    private val locale = Locale.of("ru")
    private val date = DateTimeFormatter.ofPattern("d MMMM", locale)
    private val dateWithYear = DateTimeFormatter.ofPattern("d MMMM uuuu", locale)
    private val weekday = DateTimeFormatter.ofPattern("EEEE", locale)
    private val numericDate = DateTimeFormatter.ofPattern("d.M", locale)
    private val paddedNumericDate = DateTimeFormatter.ofPattern("dd.MM", locale)
    private val answerFormats = listOf(date, dateWithYear, numericDate, paddedNumericDate)

    fun isNight(local: ZonedDateTime): Boolean = local.toLocalTime() < end

    fun draft(
        call: ToolCall,
        question: String,
        local: ZonedDateTime,
    ): ReminderDateDraft? {
        if (call.name != "create_reminder" || !isNight(local)) return null
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return null
        if (args["recurrence"]?.let { it != JsonNull } == true) return null
        val title = (args["text"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() } ?: return null
        val schedule = args["when"] as? JsonObject ?: return null
        val clock = (schedule["time"] as? JsonPrimitive)?.contentOrNull
        val wording = withoutClock(question.replace(title.content, " ", ignoreCase = true), clock)
        if (calendarDate.containsMatchIn(wording) || interval.containsMatchIn(wording)) return null
        val first = local.toLocalDate().plusDays(if (dayAfterTomorrow.containsMatchIn(wording)) 1 else 0)
        val time = JsonObject(schedule.filterKeys { it == "time" || it == "part_of_day" })
        return ReminderDateDraft(first.toString(), local.zone.id, JsonObject(mapOf("text" to title, "when" to time)))
    }

    private fun withoutClock(
        text: String,
        clock: String?,
    ): String =
        dottedClock.replace(text) { match ->
            val (hour, minute) = match.destructured
            if (clock == "${hour.padStart(2, '0')}:$minute") " " else match.value
        }

    fun question(
        draft: ReminderDateDraft,
        texts: Texts,
    ): String {
        val (first, second) = dates(draft)
        val format = if (first.year == second.year) date else dateWithYear
        return texts.get(
            "reply.reminder_date",
            mapOf("first" to describe(first, format), "second" to describe(second, format)),
        )
    }

    fun select(
        draft: ReminderDateDraft,
        text: String,
    ): ToolCall? {
        val answer = normalizeAnswer(text)
        val numberMatch = number.matchEntire(answer)
        val day = numberMatch?.groupValues?.get(1)?.toInt()
        val selected = dates(draft).singleOrNull { it.dayOfMonth == day || matchesDate(it, answer) } ?: return null
        val schedule = draft.arguments.getValue("when").jsonObject + ("date" to JsonPrimitive(selected.toString()))
        return ToolCall("direct", "create_reminder", JsonObject(draft.arguments + ("when" to JsonObject(schedule))).toString())
    }

    fun isDateAnswer(text: String): Boolean {
        val answer = normalizeAnswer(text)
        return number.matches(answer) || calendarDate.matches(answer) || relativeDay.matches(answer)
    }

    private fun normalizeAnswer(text: String): String = text.trim().trimEnd('.', '!').lowercase(locale)

    private fun dates(draft: ReminderDateDraft): List<LocalDate> {
        val first = LocalDate.parse(draft.firstDate)
        return listOf(first, first.plusDays(1))
    }

    private fun describe(
        day: LocalDate,
        format: DateTimeFormatter,
    ): String = "${day.format(format)} (${day.format(weekday)})"

    private fun matchesDate(
        day: LocalDate,
        answer: String,
    ): Boolean =
        answer == day.toString() ||
            answerFormats.any { answer == day.format(it) } ||
            answer == describe(day, date) ||
            answer == describe(day, dateWithYear)
}
