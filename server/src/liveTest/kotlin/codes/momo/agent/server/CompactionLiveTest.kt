package codes.momo.agent.server

import codes.momo.agent.AgentEvent
import codes.momo.agent.RunResult
import codes.momo.agent.server.fixtures.liveHarness
import codes.momo.agent.server.fixtures.localWorkspace
import codes.momo.agent.server.rig.assertRejected
import codes.momo.agent.server.rig.awaitRunEnd
import codes.momo.agent.server.rig.awaited
import codes.momo.agent.server.rig.compactResponse
import codes.momo.agent.server.rig.createSession
import codes.momo.agent.server.rig.events
import codes.momo.agent.server.rig.liveSettings
import codes.momo.agent.server.rig.prompt
import codes.momo.agent.server.rig.promptResponse
import codes.momo.agent.server.rig.rewindSession
import codes.momo.agent.server.rig.select
import codes.momo.agent.server.rig.sessionInfo
import codes.momo.agent.server.rig.stopResponse
import codes.momo.agent.server.rig.withLiveServer
import codes.momo.agent.server.session.SessionStatus
import codes.momo.agent.server.session.SessionSummary
import codes.momo.agent.server.storage.SelectionPatch
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompactionLiveTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    @DisplayName(
        "A compaction is busy as a run is; a stopped or failed one changes nothing; a finished one appends the " +
            "summary, after which the context is smaller and still knows the conversation, and a rewind to " +
            "before the marker undoes it"
    )
    fun compactionReplacesTheContextWithASummary() = withLiveServer { http ->
        val id = http.createSession(liveHarness(tempDir), localWorkspace(tempDir)).id
        http.compactResponse(id).assertRejected(
            "conflict",
            "a session with no model selected",
            status = HttpStatusCode.Conflict,
        )
        http.prompt(id, "Remember this passphrase: $PASSPHRASE — I will ask you to repeat it later.")
        val shortLog = http.awaitRunEnd(id)
        http.prompt(id, "Run exactly this command and then reply with a single OK: $BULKY_COMMAND")
        val longLog = http.awaitRunEnd(id)
        assertEquals(
            RunResult.Status.COMPLETED,
            assertIs<AgentEvent.RunFinished>(longLog.last()).status,
            "the bulky run completes",
        )
        val lastCall = longLog.filterIsInstance<AgentEvent.LlmCallFinished>().last()

        coroutineScope {
            val stopped = async { http.compactResponse(id) }
            awaited("a compaction reads running") {
                http.sessionInfo(id).takeIf { it.status == SessionStatus.RUNNING }
            }
            http.promptResponse(id, "Too early.").assertRejected(
                "conflict",
                "a prompt while compacting",
                status = HttpStatusCode.Conflict,
            )
            assertEquals(HttpStatusCode.OK, http.stopResponse(id).status, "a stop is answered while compacting")
            assertEquals(HttpStatusCode.OK, stopped.await().status, "a stopped compaction answers as a finished one")
        }
        assertEquals(longLog, http.events(id), "a stopped compaction logs nothing")

        http.select(id, SelectionPatch.of(liveSettings.copy(model = UNKNOWN_MODEL)))
        http.compactResponse(id).assertRejected(
            "internal_error",
            "a compaction on a model the router does not serve",
            names = "no-such-model",
            status = HttpStatusCode.InternalServerError,
        )
        assertEquals(longLog, http.events(id), "a failed compaction logs nothing")
        http.select(id, SelectionPatch.of(liveSettings))

        val finished = http.compactResponse(id)
        assertEquals(HttpStatusCode.OK, finished.status, "a compaction answers once it ended")
        assertEquals(SessionStatus.IDLE, finished.body<SessionSummary>().status, "with the session free again")
        val compactedLog = http.events(id)
        assertEquals(longLog, compactedLog.dropLast(1), "the log keeps every event and gains one")
        assertIs<AgentEvent.ContextCompacted>(compactedLog.last(), "which carries the summary")

        http.prompt(id, "Which passphrase did I ask you to remember? Reply with it verbatim.")
        val answered = http.awaitRunEnd(id)
        val answer = assertIs<AgentEvent.RunFinished>(answered.last())
        assertContains(assertNotNull(answer.finalMessage), PASSPHRASE, message = "the summary carries the passphrase")
        val nextCall = answered.filterIsInstance<AgentEvent.LlmCallFinished>().last()
        assertTrue(
            nextCall.usage.promptTokens < lastCall.usage.promptTokens,
            "the bulky tool result left the context: ${nextCall.usage.promptTokens}",
        )

        val bulkyPrompt = longLog.drop(shortLog.size).first { it is AgentEvent.RunStarted }
        http.rewindSession(id, bulkyPrompt.sequenceId)
        assertEquals(shortLog, http.events(id), "a rewind to before the marker removes it with the rest")
    }
}

private const val PASSPHRASE: String = "plugh-4172"

// Its output outweighs any summary of it, so a compaction shrinks the context measurably.
private const val BULKY_COMMAND: String = "seq 100000 103000"

private const val UNKNOWN_MODEL: String = "no-such-model:cloud"
