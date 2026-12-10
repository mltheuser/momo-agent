package codes.momo.agent.server.session

import codes.momo.agent.Agent
import codes.momo.agent.RunSettings
import codes.momo.agent.harness.Harness
import codes.momo.agent.server.cut.retryPlan
import codes.momo.agent.server.storage.SelectionPatch
import codes.momo.agent.server.storage.SessionConflictException
import codes.momo.agent.server.storage.readMetadata
import codes.momo.agent.server.storage.select
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Path

// Each refusal (a run in flight, a broken harness, a missing tool model, nothing to retry) comes before the
// first mutation, so a refused request leaves the session as it was. A retry replays settings its run started
// with, so they cover the harness already.

internal suspend fun SessionRegistry.startRun(id: String, prompt: String, settings: RunSettings) {
    val tree = settledTreeOf(id)
    tree.root.mutex.withLock {
        tree.requireNoRunInFlight()
        val harness = loadHarness(tree)
        harness.requireToolModels(settings)
        val run = withContext(Dispatchers.IO) {
            loadRun(tree, harness).also { store.select(id, SelectionPatch.of(settings)) }
        }
        launch(tree, run) { agent -> agent.send(prompt, settings) }
    }
}

internal suspend fun SessionRegistry.retryRun(id: String) {
    val tree = settledTreeOf(id)
    changes.announcing {
        tree.root.mutex.withLock {
            tree.requireNoRunInFlight()
            val harness = loadHarness(tree)
            val plan = retryPlan(withContext(Dispatchers.IO) { store.readEvents(id) })
            cutTree(tree, plan.lastSurvivingSequenceId)
            val run = withContext(Dispatchers.IO) { loadRun(tree, harness) }
            launch(tree, run) { agent -> agent.retry(plan.settings) }
        }
    }
}

/**
 * Runs as a run does: the session is busy meanwhile and a stop cancels it. Returns once it ended; a failure is
 * thrown and leaves the session as it was.
 */
internal suspend fun SessionRegistry.compact(id: String) {
    val tree = settledTreeOf(id)
    var failure: Throwable? = null
    val ended = tree.root.mutex.withLock {
        tree.requireNoRunInFlight()
        val harness = loadHarness(tree)
        val settings = withContext(Dispatchers.IO) { store.readMetadata(id) }.selection.runSettings()
            ?: throw SessionConflictException("Nothing to compact with: the session has no model selected.")
        val run = withContext(Dispatchers.IO) { loadRun(tree, harness) }
        launch(tree, run) { agent -> failure = runCatching { agent.compact(settings) }.exceptionOrNull() }
    }
    ended.join()
    // An abort is a delete or a shutdown, which answer for themselves.
    failure?.takeUnless { it is CancellationException }?.let { throw it }
}

internal suspend fun SessionRegistry.stopRun(id: String) {
    val tree = settledTreeOf(id)
    tree.root.run?.loadedAgentAt(tree.path)?.stop()
}

private suspend fun SessionRegistry.loadHarness(tree: SessionTree): Harness = withContext(Dispatchers.IO) {
    Harness.load(Path.of(store.readSessionStarted(tree.id).harnessFolder))
}

/** The returned job ends once the session's tree is free again. */
private fun SessionRegistry.launch(tree: SessionTree, active: ActiveRun, run: suspend (Agent) -> Unit): Job {
    tree.root.run = active
    changes.announce()
    return active.launch {
        try {
            run(active.agent)
        } finally {
            active.closeLogs()
            tree.root.run = null
            changes.announce()
        }
    }
}
