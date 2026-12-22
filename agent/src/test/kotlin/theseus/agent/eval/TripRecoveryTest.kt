package theseus.agent.eval

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import java.nio.file.Files
import java.nio.file.Path

@Tag("expense-trips")
class TripRecoveryTest {
    private val data = EvalData(Path.of("..").toAbsolutePath().normalize())

    @Test
    fun `resume restores both corrections before requesting only the excursion`(
        @TempDir results: Path,
    ) {
        val source = "expense-trips-" + "0".repeat(64)
        val run = Files.createDirectory(results.resolve(source))
        val fixture = requireNotNull(javaClass.getResource("/expense-resume.jsonl")).readText()
        durableWrite(run.resolve("attempts.jsonl"), fixture)
        durableWrite(run.resolve("active.json"), """{"case":"test/model:expense-trip-3"}""")
        durableWrite(run.resolve("cases.jsonl"), """{"case_id":"expense-trip-1","model":"test/model"}""")
        val replay = TripReplay(results, source, "resume")
        assertTrue("test/model:expense-trip-1" in replay.completed)
        val queue = replay.responses("test/model", "expense-trip-3")
        val fresh = FakeLlm(TripScripts.answers("Сочи").last())
        val client =
            object : LlmClient {
                override suspend fun complete(request: LlmRequest): LlmResponse = queue.take(request) ?: fresh.complete(request)
            }
        val trip = runBlocking { runTrip(EvalHarness(data, tripCases[2]), client) }
        assertEquals("true", trip.assessment["automatic_pass"].toString(), trip.transcript)
        assertTrue(queue.exhausted())
        assertTrue(
            fresh.requests
                .single()
                .messages
                .last()
                .content
                .orEmpty()
                .endsWith("я 3000 за экскурсию"),
        )
        assertTrue(Files.exists(run.resolve("active.json")))
    }

    @Test
    fun `isolated clarification restores pending purchases and records each message`(
        @TempDir results: Path,
    ) {
        val case = stagedTrips.single { it.string("id") == "expense-trip-2-step-4" }
        val client = FakeLlm()
        val trip = runBlocking { recordedTrip(EvalHarness(data, case), client, results, "test/model") }
        assertEquals("true", trip.assessment["automatic_pass"].toString(), trip.transcript)
        assertTrue(client.requests.isEmpty())
        val turns = Files.readAllLines(results.resolve("turns.jsonl"))
        assertEquals(9, turns.size)
        assertEquals(2, turns.count { "[Только новые]" in it })
        assertTrue("430000" in turns.last())
    }

    @Test
    fun `single step ends before later requests`() {
        val case = stagedTrips.single { it.string("id") == "expense-trip-1-step-2" }
        val client = FakeLlm(TripScripts.answers("Командировка")[1])
        val trip = runBlocking { runTrip(EvalHarness(data, case), client) }
        assertEquals("true", trip.assessment["automatic_pass"].toString(), trip.transcript)
        assertTrue(
            client.requests
                .single()
                .messages
                .last()
                .content
                .orEmpty()
                .endsWith("600 за воду"),
        )
    }
}
