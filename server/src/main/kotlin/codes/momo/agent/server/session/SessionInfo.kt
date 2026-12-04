package codes.momo.agent.server.session

import codes.momo.agent.AgentEvent
import codes.momo.agent.harness.Harness
import codes.momo.agent.server.storage.SessionMetadata
import codes.momo.agent.server.storage.SessionSelection
import codes.momo.agent.server.storage.ifReadable
import codes.momo.agent.server.storage.readMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path
import kotlin.time.Duration

/** What a session list shows, and what every mutation answers with. Never reads the conversation. */
@Serializable
internal data class SessionSummary(
    val id: String,
    val title: String,
    val status: SessionStatus,
    val updatedAtMillis: Long,
)

/** One session in full: the [SessionSummary]'s fields, then the detail. */
@Serializable
internal data class SessionInfo(
    val id: String,
    val title: String,
    val status: SessionStatus,
    val updatedAtMillis: Long,

    val parent: ParentSession?,
    val harnessPath: String,
    val workspace: String,
    val createdAtMillis: Long,

    val lastRun: RunStats?,

    val selection: SessionSelection,

    /** The tools taking a model in the session's harness tree, whatever the subagent depth limit offers. */
    val toolsWithModel: List<String>,
) {

    constructor(
        summary: SessionSummary,
        parent: ParentSession?,
        started: AgentEvent.SessionStarted,
        lastRun: RunStats?,
        selection: SessionSelection,
        toolsWithModel: List<String>,
    ) : this(
        id = summary.id,
        title = summary.title,
        status = summary.status,
        updatedAtMillis = summary.updatedAtMillis,
        parent = parent,
        harnessPath = started.harnessFolder,
        workspace = started.workspace,
        createdAtMillis = started.timestampMillis,
        lastRun = lastRun,
        selection = selection,
        toolsWithModel = toolsWithModel,
    )
}

@Serializable
internal data class ParentSession(val id: String, val title: String)

@Serializable
internal enum class SessionStatus {

    @SerialName("running")
    RUNNING,

    @SerialName("idle")
    IDLE,
}

@Serializable
internal data class RunStats(
    val turnsUsed: Int,
    val totalTokens: Int,

    val elapsed: Duration,
)

internal suspend fun SessionRegistry.list(workspace: String): List<SessionSummary> = withContext(Dispatchers.IO) {
    ids.mapNotNull { id ->
        store.ifReadable {
            readSessionStarted(id)
                .takeIf { it.parent == null && it.workspace == workspace }
                ?.let { started ->
                    started.timestampMillis to summaryOf(SessionTree(listOf(id), entry(id)), readMetadata(id))
                }
        }
    }.sortedBy { (createdAtMillis, _) -> createdAtMillis }.map { (_, summary) -> summary }
}

internal suspend fun SessionRegistry.summary(id: String): SessionSummary {
    val tree = treeOf(id)
    return withContext(Dispatchers.IO) { summaryOf(tree, store.readMetadata(id)) }
}

internal suspend fun SessionRegistry.info(id: String): SessionInfo {
    val tree = settledTreeOf(id)
    return withContext(Dispatchers.IO) {
        val events = store.readEvents(id)
        val started = events.sessionStarted()
        val metadata = store.readMetadata(id)
        SessionInfo(
            summary = summaryOf(tree, metadata),
            parent = started.parent?.let { ParentSession(it, store.readMetadata(it).title) },
            started = started,
            lastRun = events.lastRunStats(),
            selection = metadata.selection,
            toolsWithModel = Harness.load(Path.of(started.harnessFolder)).toolsWithModel(),
        )
    }
}

private suspend fun SessionRegistry.summaryOf(tree: SessionTree, metadata: SessionMetadata): SessionSummary =
    SessionSummary(
        id = tree.id,
        title = metadata.title,
        status = if (tree.root.run?.isRunning(tree.path) == true) SessionStatus.RUNNING else SessionStatus.IDLE,
        updatedAtMillis = store.lastWrittenMillis(tree.id),
    )

internal fun List<AgentEvent>.sessionStarted(): AgentEvent.SessionStarted = first() as AgentEvent.SessionStarted

internal val AgentEvent.SessionStarted.harnessFolder: String
    get() = checkNotNull(harnessPath) { "Session $sessionId runs a harness without a folder." }

internal fun List<AgentEvent>.lastRunStats(): RunStats? {
    if (none { it is AgentEvent.RunStarted }) {
        return null
    }
    val run = takeLastWhile { it !is AgentEvent.RunStarted }
    val finished = run.filterIsInstance<AgentEvent.RunFinished>().lastOrNull()
    return if (finished != null) {
        RunStats(finished.turnsUsed, finished.usage.totalTokens, finished.elapsed)
    } else {
        val turns = run.filterIsInstance<AgentEvent.LlmCallFinished>()
        RunStats(
            turnsUsed = turns.size,
            totalTokens = turns.sumOf { it.usage.totalTokens },
            elapsed = run.filterIsInstance<AgentEvent.BudgetUpdated>().lastOrNull()?.elapsed ?: Duration.ZERO,
        )
    }
}
