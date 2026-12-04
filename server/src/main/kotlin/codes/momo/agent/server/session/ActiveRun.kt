package codes.momo.agent.server.session

import codes.momo.agent.Agent
import codes.momo.agent.AgentEvent
import codes.momo.agent.AgentEventListener
import codes.momo.agent.RunSettings
import codes.momo.agent.environment.ExecutionEnvironment
import codes.momo.agent.harness.Harness
import codes.momo.agent.loadedSubagentBySessionId
import codes.momo.agent.server.storage.CorruptSessionException
import codes.momo.agent.server.storage.EventLogWriter
import codes.momo.agent.server.storage.readEventsOrNull
import codes.momo.agent.server.storage.readMetadata
import codes.momo.agent.subagentBySessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal class ActiveRun(
    val path: List<String>,
    val agent: Agent,
    private val logs: ConcurrentHashMap<String, EventLogWriter>,
) {

    private val job = Job()

    fun launch(block: suspend () -> Unit) {
        CoroutineScope(job + Dispatchers.Default).launch { block() }
    }

    suspend fun abort() {
        withContext(NonCancellable) { job.cancelAndJoin() }
    }

    suspend fun isRunning(path: List<String>): Boolean = path == this.path || loadedAgentAt(path)?.isRunning == true

    suspend fun agentAt(path: List<String>): Agent? =
        descendantIds(path)?.fold(agent as Agent?) { current, childId -> current?.subagentBySessionId(childId) }

    suspend fun loadedAgentAt(path: List<String>): Agent? =
        descendantIds(path)?.fold(agent as Agent?) { current, childId -> current?.loadedSubagentBySessionId(childId) }

    fun closeLogs() {
        logs.forEach { (sessionId, log) ->
            runCatching { log.close() }.onFailure { logger.error("Closing session $sessionId's event log failed.", it) }
        }
    }

    private fun descendantIds(path: List<String>): List<String>? =
        path.drop(this.path.size).takeIf { path.take(this.path.size) == this.path }
}

private val logger: Logger = LoggerFactory.getLogger(ActiveRun::class.java)

internal class TreeMemberListener(
    private val registry: SessionRegistry,
    private val logs: ConcurrentHashMap<String, EventLogWriter>,
    private val log: EventLogWriter,
) : AgentEventListener {

    override fun onEvent(event: AgentEvent) {
        log.onEvent(event)
        registry.changes.announce()
    }

    override fun listenerForSubagent(name: String, sessionId: String): AgentEventListener {
        registry.register(sessionId)
        val log = logs.computeIfAbsent(sessionId) { EventLogWriter(registry.store, sessionId, titleIfStarted = name) }
        return TreeMemberListener(registry, logs, log)
    }

    override suspend fun settingsFor(sessionId: String): RunSettings? = withContext(Dispatchers.IO) {
        registry.store.readMetadata(sessionId).selection.runSettings()
    }

    override suspend fun storedEventsFor(sessionId: String): List<AgentEvent>? = withContext(Dispatchers.IO) {
        registry.store.readEventsOrNull(sessionId)
    }
}

internal fun SessionRegistry.loadRun(tree: SessionTree, harness: Harness): ActiveRun {
    val started = store.readSessionStarted(tree.id)
    val environment = ExecutionEnvironment(Path.of(started.workspace))
    val logs = ConcurrentHashMap<String, EventLogWriter>()
    val log = EventLogWriter(store, tree.id).also { logs[tree.id] = it }
    val listener = TreeMemberListener(this, logs, log)
    val agent = try {
        Agent.load(store.readEvents(tree.id), harness, client, environment, listener)
    } catch (unsettled: IllegalArgumentException) {
        log.close()
        throw CorruptSessionException(tree.id, unsettled.message, unsettled)
    }
    return ActiveRun(tree.path, agent, logs)
}
