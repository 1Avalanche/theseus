package theseus.agent.eval

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import java.nio.file.Files
import java.nio.file.Path

/** Продолжение пишет отдельный отчёт. Исходный маркер и резервы остаются в журнале. */
internal class TripReplay(
    results: Path,
    source: String,
    val caseId: String,
) {
    init {
        require(Regex("expense-trips-[0-9a-f]{64}").matches(source))
        require(caseId == "resume" || tripCases.any { it.string("id") == caseId })
    }

    private val directory = results.resolve(source)
    val suffix = "-${source.takeLast(8)}-$caseId"
    private val resume = caseId == "resume"
    private val interrupted = if (resume) objectJson(Files.readString(directory.resolve("active.json"))).string("case") else null
    val completed =
        if (resume && Files.exists(directory.resolve("cases.jsonl"))) {
            Files
                .readAllLines(
                    directory.resolve("cases.jsonl"),
                ).map(::objectJson)
                .map { it.string("model") + ":" + it.string("case_id") }
                .toSet()
        } else {
            emptySet()
        }
    private val attempts = Files.readAllLines(directory.resolve("attempts.jsonl")).map(::objectJson)

    fun includes(id: String) = resume || caseId == id

    fun responses(
        model: String,
        id: String,
    ): TripResponses {
        val rows = attempts.filter { it.string("case_id") == id && it.string("model") == model }
        if (!resume) require(rows.size == 1)
        if (resume && "$model:$id" != interrupted) require(rows.isEmpty())
        val saved = rows.takeWhile { "error" !in it }
        require(saved.size == rows.size || saved.size == rows.size - 1)
        require(saved.all { it.string("actual_model") == model })
        return TripResponses(model, saved, resume)
    }
}

internal class TripResponses(
    private val model: String,
    saved: List<kotlinx.serialization.json.JsonObject>,
    private val verify: Boolean,
) {
    private val queue = ArrayDeque(saved)

    fun exhausted() = queue.none { it.string("role") != "summary" }

    fun take(request: LlmRequest): LlmResponse? {
        while (request.role == "main" && queue.firstOrNull()?.string("role") == "summary") queue.removeFirst()
        val saved = queue.firstOrNull() ?: return null
        check(request.role == saved.string("role")) { "Изменился порядок ролей" }
        if (verify) {
            val previous =
                saved
                    .rows("dialog")
                    .last()
                    .jsonObject
                    .string("content")
                    .substringAfterLast("\n\n")
            check(
                previous.isNotBlank() &&
                    request.messages
                        .last()
                        .content
                        .orEmpty()
                        .endsWith(previous),
            ) { "Изменилась реплика" }
        }
        queue.removeFirst()
        val calls =
            saved.rows("calls").mapIndexed { index, item ->
                val call = item.jsonObject
                ToolCall("replayed-$index", call.string("tool"), call.string("arguments"))
            }
        val content = saved["content"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        return LlmResponse(ChatMessage(Role.ASSISTANT, content, calls), model, null)
    }
}
