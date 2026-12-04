package codes.momo.agent.server

import ai.router.sdk.ModelList
import ai.router.sdk.chat.ChatFeature
import ai.router.sdk.chat.ChatModel
import ai.router.sdk.chat.ReasoningEffort
import codes.momo.agent.AgentEvent
import codes.momo.agent.server.fixtures.harnessPath
import codes.momo.agent.server.fixtures.localWorkspace
import codes.momo.agent.server.fixtures.writeHarness
import codes.momo.agent.server.rig.assertRejected
import codes.momo.agent.server.rig.chatModelsResponse
import codes.momo.agent.server.rig.createSession
import codes.momo.agent.server.rig.createSessionResponse
import codes.momo.agent.server.rig.deleteResponse
import codes.momo.agent.server.rig.deleteSession
import codes.momo.agent.server.rig.deleteTemplateResponse
import codes.momo.agent.server.rig.events
import codes.momo.agent.server.rig.eventsResponse
import codes.momo.agent.server.rig.liveChatModel
import codes.momo.agent.server.rig.liveSettings
import codes.momo.agent.server.rig.promptResponse
import codes.momo.agent.server.rig.putTemplate
import codes.momo.agent.server.rig.putTemplateResponse
import codes.momo.agent.server.rig.rawCreateSessionResponse
import codes.momo.agent.server.rig.rawPromptResponse
import codes.momo.agent.server.rig.rawRewindResponse
import codes.momo.agent.server.rig.rawSelectResponse
import codes.momo.agent.server.rig.renameResponse
import codes.momo.agent.server.rig.renameSession
import codes.momo.agent.server.rig.retryResponse
import codes.momo.agent.server.rig.rewindResponse
import codes.momo.agent.server.rig.select
import codes.momo.agent.server.rig.selectResponse
import codes.momo.agent.server.rig.sessionInfo
import codes.momo.agent.server.rig.sessionInfoResponse
import codes.momo.agent.server.rig.sessions
import codes.momo.agent.server.rig.sessionsResponse
import codes.momo.agent.server.rig.sharedLiveServer
import codes.momo.agent.server.rig.stopResponse
import codes.momo.agent.server.rig.templateNames
import codes.momo.agent.server.rig.templateResponse
import codes.momo.agent.server.rig.withChangeStream
import codes.momo.agent.server.rig.withLiveServer
import codes.momo.agent.server.session.SessionStatus
import codes.momo.agent.server.session.SessionSummary
import codes.momo.agent.server.storage.ChatSelection
import codes.momo.agent.server.storage.SelectionPatch
import codes.momo.agent.server.storage.SessionSelection
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionSurfaceLiveTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    @DisplayName("Lifecycle: create, get, list, delete — each mutation followed by a change-stream signal")
    fun lifecycleWithTheChangeStream() = withLiveServer { http ->
        val harness = harnessPath(tempDir)
        val workspace = localWorkspace(tempDir, "lifecycle")

        http.withChangeStream { stream ->

            val first = stream.signalled("creating a session") { http.createSession(harness, workspace) }
            val second = stream.signalled("creating a second session") { http.createSession(harness, workspace) }
            assertNotEquals(first.id, second.id)
            assertTrue(first.id.isNotBlank())
            assertEquals("harness", first.title, "the title defaults to the harness folder's name")
            assertEquals(SessionStatus.IDLE, first.status)
            val detail = http.sessionInfo(first.id)
            assertEquals(Path.of(harness).toRealPath().toString(), detail.harnessPath, "the canonical folder")
            assertEquals(Path.of(workspace).toRealPath().toString(), detail.workspace, "the real path")
            assertNull(detail.parent, "a root has no parent")
            assertNull(detail.lastRun, "no run happened yet")
            assertEquals(SessionSelection.NONE, detail.selection, "nothing selected yet")
            assertEquals(emptyList(), detail.toolsWithModel, "a bash-only harness has no tool taking a model")
            assertTrue(detail.createdAtMillis > 0)
            assertEquals(
                first,
                SessionSummary(detail.id, detail.title, detail.status, detail.updatedAtMillis),
                "the detail starts with the summary's fields",
            )
            assertEquals(listOf(first, second), http.sessions(workspace), "the list holds the summaries, oldest first")

            val stopped = http.stopResponse(first.id)
            assertEquals(HttpStatusCode.OK, stopped.status, stopped.bodyAsText())
            assertEquals(SessionStatus.IDLE, stopped.body<SessionSummary>().status, "a stop with no run is a no-op")

            stream.signalled("deleting") { http.deleteSession(first.id) }
            val lookup = http.sessionInfoResponse(first.id)
            assertEquals(HttpStatusCode.NotFound, lookup.status)
            assertEquals("unknown_session", lookup.body<ApiError>().code)
            assertEquals(listOf(second.id), http.sessions(workspace).map { it.id }, "a deleted session leaves the list")
            assertFalse(
                sharedLiveServer.dataDir.resolve("sessions/${first.id}").isDirectory(),
                "a deleted session leaves the store",
            )
        }
    }

    @Test
    @DisplayName("Validation is a 400 invalid_request (or a named code) on every surface, changing nothing")
    fun validationIsA400Everywhere() = withLiveServer { http ->
        val harness = harnessPath(tempDir)
        val workspace = localWorkspace(tempDir)
        val missing = tempDir.resolve("no-such-folder").toString()

        http.createSessionResponse(CreateSessionRequest(missing, workspace))
            .assertRejected("invalid_harness", "a missing harness folder", names = missing)
        val broken = writeHarness(tempDir.resolve("broken"), subagents = mapOf("helper" to "../nowhere")).toString()
        http.createSessionResponse(CreateSessionRequest(broken, workspace))
            .assertRejected("invalid_harness", "a broken subagent reference", names = "'helper'")
        http.createSessionResponse(CreateSessionRequest(harness, missing))
            .assertRejected("invalid_environment", "a missing workspace folder", names = missing)
        http.rawCreateSessionResponse(
            """{"harnessPath": ${Json.encodeToString(harness)}, "workspace": ${Json.encodeToString(workspace)}, """ +
                """"privilege": "passwordless_sudo"}""",
        ).assertRejected("invalid_request", "a declared privilege")

        val id = http.createSession(harness, workspace).id
        val before = http.events(id)

        http.promptResponse(id, "   ").assertRejected("invalid_request", "a blank prompt")
        http.promptResponse(id, "go", liveSettings.copy(model = "   "))
            .assertRejected("invalid_request", "a blank model")
        http.rawPromptResponse(id, """{"prompt": "go", "reasoningEffort": "low"}""")
            .assertRejected("invalid_request", "a missing model")
        http.rawPromptResponse(id, """{"prompt": "go", "model": "m"}""")
            .assertRejected("invalid_request", "a missing reasoning effort")
        http.rawPromptResponse(id, """{"prompt": "go", "model": "m", "reasoningEffort": "ultra"}""")
            .assertRejected("invalid_request", "an unknown reasoning effort")

        http.renameResponse(id, "   ").assertRejected("invalid_request", "a blank title")
        http.selectResponse(id, SelectionPatch(chat = ChatSelection("   ", ReasoningEffort.HIGH)))
            .assertRejected("invalid_request", "a blank model selection")
        http.rawSelectResponse(id, """{"chat": {"reasoningEffort": "high"}}""")
            .assertRejected("invalid_request", "a selection without a model")
        http.rawSelectResponse(id, """{"chat": {"model": "m"}}""")
            .assertRejected("invalid_request", "a selection without a reasoning effort")
        http.selectResponse(id, SelectionPatch()).assertRejected("invalid_request", "an empty selection")
        http.selectResponse(id, SelectionPatch(toolModels = mapOf("bash" to "m")))
            .assertRejected("invalid_request", "a model for a tool that takes none", names = "bash")
        http.selectResponse(id, SelectionPatch(toolModels = mapOf("web_search" to " ")))
            .assertRejected("invalid_request", "a blank tool model")
        http.rawPromptResponse(id, """{"prompt": "go", "model": "m", "reasoningEffort": "low"}""")
            .assertRejected("invalid_request", "a prompt without tool models")
        http.promptResponse(id, "go", liveSettings.copy(toolModels = mapOf("bash" to "m")))
            .assertRejected("invalid_request", "a prompt naming a model for a tool that takes none", names = "bash")

        http.rewindResponse(
            id,
            before.first().sequenceId
        ).assertRejected("invalid_request", "naming the session_started")
        http.rewindResponse(id, before.last().sequenceId + 100)
            .assertRejected("invalid_request", "an absent sequence ID")
        listOf("{}", """{"firstDeletedSequenceId": "not-a-number"}""").forEach { body ->
            http.rawRewindResponse(id, body).assertRejected("invalid_request", "rewind body '$body'")
        }

        http.sessionsResponse(workspace = null).assertRejected("invalid_request", "an unscoped listing")
        http.sessionsResponse(workspace = "relative/path").assertRejected("invalid_request", "a relative workspace")

        assertEquals(before, http.events(id), "a rejected request leaves the log as it was")
    }

    @Test
    @DisplayName(
        "Unknown is a 404 unknown_session on every route, a foreign workspace included; one folder is one scope"
    )
    fun unknownAndForeignSessionsAre404() = withLiveServer { http ->
        val unknown = "no-such-id"
        mapOf(
            "get" to http.sessionInfoResponse(unknown),
            "prompt" to http.promptResponse(unknown, "hello"),
            "rename" to http.renameResponse(unknown, "title"),
            "select" to http.selectResponse(unknown, SelectionPatch(chat = PICKED)),
            "rewind" to http.rewindResponse(unknown, 0),
            "retry" to http.retryResponse(unknown),
            "stop" to http.stopResponse(unknown),
            "delete" to http.deleteResponse(unknown),
            "events" to http.eventsResponse(unknown),
        ).forEach { (route, response) ->
            assertEquals(HttpStatusCode.NotFound, response.status, route)
            assertEquals("unknown_session", response.body<ApiError>().code, route)
        }

        val projectA = localWorkspace(tempDir, "scoped-a")
        val projectB = localWorkspace(tempDir, "scoped-b")
        val inA = http.createSession(harnessPath(tempDir), projectA).id
        val inB = http.createSession(harnessPath(tempDir), projectB).id
        assertEquals(listOf(inA), http.sessions(projectA).map { it.id }, "the listing is scoped to its workspace")
        val foreign = http.sessionInfoResponse(inB, projectA)
        assertEquals(HttpStatusCode.NotFound, foreign.status)
        assertEquals("unknown_session", foreign.body<ApiError>().code, "a foreign session must look nonexistent")
        assertEquals(HttpStatusCode.OK, http.sessionInfoResponse(inA, projectA).status, "own scope")

        val linkToA = tempDir.resolve("link-to-a").createSymbolicLinkPointingTo(Path.of(projectA)).toString()
        listOf("$projectA/", "$projectA/.", "$projectA/../scoped-a", linkToA)
            .forEach { spelling ->
                assertEquals(listOf(inA), http.sessions(spelling).map { it.id }, "spelling: $spelling")
            }
    }

    @Test
    @DisplayName("Rename and select change the session beside its log, each ringing the change stream")
    fun renameAndSelectBetweenRuns() = withLiveServer { http ->
        val id = http.createSession(harnessPath(tempDir), localWorkspace(tempDir, "metadata")).id

        http.withChangeStream { stream ->
            val renamed = stream.signalled("a rename") { http.renameSession(id, "Chosen title") }
            assertEquals("Chosen title", renamed.title)
            assertEquals(SessionStatus.IDLE, renamed.status, "a rename starts no run")
            val selected = stream.signalled("a selection") { http.select(id, SelectionPatch(chat = PICKED)) }
            assertEquals(SessionStatus.IDLE, selected.status, "a selection starts no run")
        }
        assertIs<AgentEvent.SessionStarted>(http.events(id).single(), "neither is an event of the conversation")
        val info = http.sessionInfo(id)
        assertEquals("Chosen title", info.title)
        assertEquals(SessionSelection(PICKED, emptyMap()), info.selection)
        assertEquals("Chosen title", http.sessions(localWorkspace(tempDir, "metadata")).single().title, "listed too")
    }

    @Test
    @DisplayName(
        "Corrupt stored state is loud, never poison: a 500 on lookup, deletable, " +
            "and listed only while its first line still reads"
    )
    fun corruptStateIsLoudNeverPoison() = withLiveServer { http ->
        val workspace = localWorkspace(tempDir, "shared")
        val healthy = http.createSession(harnessPath(tempDir), workspace)

        CORRUPT_LOGS.forEach { (what, corruption) ->
            val corrupt = http.createSession(harnessPath(tempDir), workspace)
            val log = sharedLiveServer.dataDir.resolve("sessions/${corrupt.id}/events.jsonl")
            val listed = corruption.keepsFirstLine
            log.writeBytes((if (listed) log.readBytes() else byteArrayOf()) + corruption.bytes)
            try {
                assertEquals(
                    listOfNotNull(healthy.id, corrupt.id.takeIf { listed }),
                    http.sessions(workspace).map { it.id },
                    "$what: the list reads no further than a log's first line",
                )
                val lookup = http.sessionInfoResponse(corrupt.id)
                assertEquals(HttpStatusCode.InternalServerError, lookup.status, what)
                assertEquals("corrupt_session", lookup.body<ApiError>().code, what)
            } finally {
                http.deleteSession(corrupt.id)
            }
            assertEquals(HttpStatusCode.NotFound, http.sessionInfoResponse(corrupt.id).status, what)
        }
        assertEquals(healthy.id, http.sessionInfo(healthy.id).id, "the healthy neighbour is untouched")
    }

    @Test
    @DisplayName(
        "GET /v1/chat/models serves the router's chat catalog in its own shape, filtered to what an agent run can use"
    )
    fun chatModelsServeTheUsableCatalog() = withLiveServer { http ->
        val response = http.chatModelsResponse()
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.OK, response.status, body)

        assertContains(body, "\"provider_type\"")
        assertContains(body, "\"features\"")
        val served = response.body<ModelList<ChatModel>>()
        assertContains(
            served.data.map { it.model },
            liveChatModel,
            "the model this tier converses with must survive the route's tools filter",
        )
        served.data.forEach { model ->
            assertTrue(model.has(ChatFeature.TOOLS), "an agent run needs tools: $model")
        }
    }

    @Test
    @DisplayName(
        "Templates: PUT lands as a file, the list sorts, GET reads back, DELETE removes the file, " +
            "a blank body is 400, a missing name 404"
    )
    fun templates() = withLiveServer { http ->

        val review = "surface-review"
        val bugfix = "surface-bugfix"
        val file = sharedLiveServer.dataDir.resolve("templates/$review.md")

        assertEquals(TemplateResponse(review, "Review this diff."), http.putTemplate(review, "Review this diff."))
        assertTrue(file.isRegularFile(), "the template lands as $file")
        assertEquals("Review this diff.", file.readText())
        http.putTemplate(bugfix, "Fix the bug.")
        assertEquals(listOf(bugfix, review), http.templateNames().filter { it.startsWith("surface-") }, "sorted")

        val read = http.templateResponse(review)
        assertEquals(HttpStatusCode.OK, read.status)
        assertEquals(TemplateResponse(review, "Review this diff."), read.body())
        http.putTemplate(review, "Review this diff carefully.")
        assertEquals("Review this diff carefully.", file.readText(), "a second PUT overwrites")

        http.putTemplateResponse(review, "   ").assertRejected("invalid_request", "a blank template body")
        assertEquals("Review this diff carefully.", file.readText(), "a rejected body leaves the file alone")

        val missing = http.templateResponse("surface-no-such-template")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("unknown_template", missing.body<ApiError>().code)

        assertEquals(HttpStatusCode.NoContent, http.deleteTemplateResponse(review).status)
        assertFalse(file.isRegularFile(), "DELETE removes $file")
        assertEquals(listOf(bugfix), http.templateNames().filter { it.startsWith("surface-") }, "no longer listed")
        val deletedAgain = http.deleteTemplateResponse(review)
        assertEquals(HttpStatusCode.NotFound, deletedAgain.status)
        assertEquals("unknown_template", deletedAgain.body<ApiError>().code)
    }
}

private val PICKED = ChatSelection("picked-model", ReasoningEffort.HIGH)

private class Corruption(val bytes: ByteArray, val keepsFirstLine: Boolean = false)

private val CORRUPT_LOGS: Map<String, Corruption> = mapOf(
    "not JSON" to Corruption("not json".toByteArray()),
    "not UTF-8" to Corruption(byteArrayOf(0xFF.toByte())),
    "broken after its first line" to Corruption("not json\n{}\n".toByteArray(), keepsFirstLine = true),
)
