package theseus.agent.eval

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import theseus.agent.expense.EXPENSE_TOOL
import theseus.agent.expense.expenseIntent
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall

internal val stagedTrips by lazy {
    tripCases.flatMapIndexed { index, case ->
        (1..listOf(3, 4, 5, 6, 8, 2)[index]).map { step ->
            JsonObject(case + mapOf("id" to JsonPrimitive("${case.string("id")}-step-$step"), "step" to JsonPrimitive(step)))
        }
    }
}

internal object TripScripts {
    private val scripts = objectJson(requireNotNull(javaClass.getResource("/expense-trips.json")).readText())

    fun answers(name: String) =
        scripts.rows(name).map { row ->
            val calls =
                row.jsonArray.mapIndexed { i, value ->
                    val call = value.jsonObject
                    ToolCall("trip-$i", call.string("tool"), call.getValue("body").toString())
                }
            ChatMessage(Role.ASSISTANT, null, calls)
        }
}

/** До выбранной реплики воспроизводим эталонный диалог, включая уточнения и кнопки. */
internal class TripRun(
    case: JsonObject,
    private val client: LlmClient,
    val checkpoint: (String) -> Unit = {},
) : LlmClient {
    private val target = case["step"]?.toString()?.toInt()
    private val answers by lazy { ArrayDeque(TripScripts.answers(case.string("trip"))) }
    var failureKind: String? = null
        private set
    var step = 0
        private set
    var requests = 0
        private set

    fun next() {
        if (target == step) throw StepComplete()
        failureKind = null
        step++
    }

    override suspend fun complete(request: LlmRequest): LlmResponse {
        requests++
        if (target == null || step == target) {
            val result = client.complete(request)
            if (request.role == "main") {
                val calls = result.message.toolCalls
                val invalid = calls.isEmpty() || calls.any { it.name == EXPENSE_TOOL && it.expenseIntent() == null }
                failureKind = if (invalid) "model_output" else null
            }
            return result
        }
        failureKind = "fixture"
        val message = if (request.role == "summary") ChatMessage(Role.ASSISTANT, "Обсуждали поездку.") else answers.removeFirst()
        return LlmResponse(message, "fixture", null)
    }
}

internal class StepComplete : RuntimeException()
