package theseus.agent.eval

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.llm.LlmClient
import java.nio.file.Path

internal suspend fun recordedTrip(
    harness: EvalHarness,
    client: LlmClient,
    run: Path,
    model: String,
): TripResult {
    val case = harness.case.string("id")

    fun record(
        kind: String,
        data: String,
    ) {
        append(
            run.resolve("turns.jsonl"),
            buildJsonObject {
                put("case_id", case)
                put("model", model)
                put("kind", kind)
                put("detail", data)
            },
        )
    }
    return try {
        runTrip(harness, client) { record("turn", it) }
    } catch (failure: Exception) {
        record(if (failure is TimeoutCancellationException) "timeout" else "infrastructure", failure.javaClass.simpleName)
        throw failure
    }
}

internal fun tripDetails(attempts: List<JsonObject>): String {
    val rows = attempts.filter { "dialog" in it }
    if (rows.isEmpty()) return ""
    return "\n\n## Запросы модели\n\n" +
        rows.joinToString("\n\n") {
            val title = "${it.string("case_id")} / ${it.string("model")} / ${it.string("role")}"
            "### $title\n\n${it["latency_ms"]} мс · ${it["cost_usd"]} USD\n\n" +
                "Контекст и инструменты\n\n${it["dialog"]}\n\n${it["tools"]}\n\nИсходные вызовы\n\n${it["calls"]}"
        }
}
