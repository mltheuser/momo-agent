package codes.momo.agent

import ai.router.sdk.AiRouterClient
import ai.router.sdk.chat.ChatMessage
import ai.router.sdk.chat.ChatResponse
import ai.router.sdk.chat.ChatSettings
import ai.router.sdk.chat.ChatUsage
import ai.router.sdk.chat.FinishReason
import ai.router.sdk.chat.ToolCall
import ai.router.sdk.chat.ToolDefinition
import codes.momo.agent.environment.ExecutionEnvironment
import codes.momo.agent.harness.Harness
import codes.momo.agent.harness.SUBAGENT_TOOL_NAMES
import codes.momo.agent.internal.AgentEventEmitter
import codes.momo.agent.internal.COMPACTION_PROMPT
import codes.momo.agent.internal.RETRY_BACKOFFS
import codes.momo.agent.internal.RunBudgets
import codes.momo.agent.internal.SessionState
import codes.momo.agent.internal.asLoggedMedia
import codes.momo.agent.internal.awaitsModel
import codes.momo.agent.internal.coreToolRegistry
import codes.momo.agent.internal.cutShortByRunEnd
import codes.momo.agent.internal.cutShortToolResult
import codes.momo.agent.internal.resolvePromptAttachments
import codes.momo.agent.internal.restoredSession
import codes.momo.agent.internal.retryTransientFailures
import codes.momo.agent.internal.summaryMessage
import codes.momo.agent.internal.systemMessage
import codes.momo.agent.internal.toolResultMessage
import codes.momo.agent.internal.unansweredToolCalls
import codes.momo.agent.internal.userMessage
import codes.momo.agent.subagent.Subagents
import codes.momo.agent.tool.ToolContext
import codes.momo.agent.tool.ToolDependencies
import codes.momo.agent.tool.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

@Suppress("TooManyFunctions")
public class Agent internal constructor(
    private val harness: Harness,
    private val client: AiRouterClient,
    private val environment: ExecutionEnvironment,
    private val eventListener: AgentEventListener,
    session: SessionState,
) {

    public constructor(
        harness: Harness,
        client: AiRouterClient,
        environment: ExecutionEnvironment,
        eventListener: AgentEventListener = NoOpAgentEventListener,
    ) : this(harness, client, environment, eventListener, SessionState.Fresh())

    internal val subagents: Subagents =
        Subagents(this, harness.subagents.keys, client, session.spawned)

    private val depth: Int = session.depth

    private val registry: ToolRegistry

    private val toolDefinitions: List<ToolDefinition>

    init {
        val coreRegistry = coreToolRegistry(
            ToolDependencies(environment.workspacePath, environment.privilege, client, subagents, harness.subagents),
        )

        val offered = if (harness.subagents.isNotEmpty() && depth < RunBudgets.MAX_SUBAGENT_DEPTH) {
            harness.tools + SUBAGENT_TOOL_NAMES
        } else {
            harness.tools
        }
        registry = coreRegistry.restrictedTo(offered)
        toolDefinitions = registry.definitions(offered)
    }

    private val running = AtomicBoolean(false)

    public val isRunning: Boolean
        get() = running.get()

    private val emitter = AgentEventEmitter(eventListener, session.nextSequenceId)

    public val sessionId: String = session.id

    private val startingSettings: RunSettings? = session.startingSettings

    internal suspend fun runSettings(): RunSettings =
        eventListener.settingsFor(sessionId) ?: checkNotNull(startingSettings) {
            "session $sessionId was started without settings; only a root can lack them."
        }

    private val history: MutableList<ChatMessage> = mutableListOf<ChatMessage>().apply {
        add(systemMessage(harness.instructions))
        addAll(session.conversation)
    }

    @Volatile // stop() reads it from the caller's thread; the run writes it from its own.
    private var currentRun: RunState? = null

    @Volatile // As currentRun.
    private var compaction: Job? = null

    init {
        if (session is SessionState.Fresh) {
            emitter.emit { id, at ->
                AgentEvent.SessionStarted(
                    sequenceId = id,
                    timestampMillis = at,
                    sessionId = sessionId,
                    harnessPath = harness.folder?.toString(),
                    workspace = environment.workspacePath,
                    parent = session.parent,
                    depth = depth,
                    settings = startingSettings,
                )
            }
        }
    }

    public suspend fun send(text: String, settings: RunSettings): RunResult = guardedRun(text, settings)

    public suspend fun retry(settings: RunSettings): RunResult {
        require(history.last().awaitsModel) {
            "Nothing to retry: the conversation is not waiting on the model."
        }
        return guardedRun(newUserMessage = null, settings)
    }

    private suspend fun guardedRun(newUserMessage: String?, settings: RunSettings): RunResult {
        check(running.compareAndSet(false, true)) {
            "A run is already running on this agent — await the active one before starting another."
        }

        val run = RunState(settings, loop = Job(coroutineContext[Job]))
        try {
            return executeRun(newUserMessage, run)
        } finally {
            run.loop.complete()
            running.set(false)

            run.ended.complete()
        }
    }

    /**
     * Replaces the conversation so far with a summary [settings]' model writes. A [stop] ends it with nothing
     * changed; a failure is thrown, with nothing changed either.
     */
    public suspend fun compact(settings: RunSettings) {
        check(running.compareAndSet(false, true)) {
            "A run is already running on this agent — await the active one before compacting."
        }
        val job = Job(coroutineContext[Job])
        compaction = job
        try {
            val summary = withContext(job) { summaryOf(settings) }
            emitter.emit { id, at -> AgentEvent.ContextCompacted(id, at, summary) }
            history.subList(1, history.size).clear()
            history += summaryMessage(summary)
        } catch (cancellation: CancellationException) {
            if (!cancellation.isRunStopped()) {
                throw cancellation
            }
        } finally {
            compaction = null
            job.complete()
            running.set(false)
        }
    }

    // The run's own tools and prefix: the provider's prompt cache is reused, and a history holding tool calls
    // stays valid.
    private suspend fun summaryOf(settings: RunSettings): String {
        val chatSettings = ChatSettings(settings.model, settings.reasoningEffort, tools = toolDefinitions)
        val response = client.chat.send(chatSettings, history + userMessage(COMPACTION_PROMPT))
        val summary = response.message.text
        check(response.message.toolCalls.isEmpty() && summary.isNotBlank()) {
            "The model answered the summary request without a summary (finish_reason '${response.finishReason}')."
        }
        return summary
    }

    public suspend fun stop() {
        compaction?.let { compacting ->
            compacting.cancel(RunStoppedException())
            compacting.join()
        }
        val run = currentRun ?: return
        // The cause is what makes this a stop, not an abort: every run cancelled by it, child runs the loop is
        // awaiting included, records STOPPED and stays promptable. A cancel without it records nothing.
        run.loop.cancel(RunStoppedException())
        run.ended.join()
    }

    private suspend fun executeRun(newUserMessage: String?, run: RunState): RunResult {
        currentRun = run
        var status: RunResult.Status? = null
        try {
            if (newUserMessage != null) {
                openRun(newUserMessage, run.settings)
            }
            status = withContext(run.loop) { runLoop(run) }
        } catch (cancellation: CancellationException) {
            if (!cancellation.isRunStopped()) {
                throw cancellation
            }
            status = run.decided ?: RunResult.Status.STOPPED
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            // Exception, never Throwable: a JVM Error propagates and leaves the run without a run_finished.
            run.failure = failure
            status = RunResult.Status.ERROR
        } finally {
            currentRun = null
        }
        val result = RunResult(checkNotNull(status), run.finalMessage, run.failure, run.lastCallPromptTokens)
        if (result.status == RunResult.Status.ERROR) {
            try {
                logger.error("A run on session $sessionId ended in error.", result.error)
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            }
        }
        finishCutShortCalls(run, result.status)
        emitRunFinished(run, result)
        return result
    }

    private fun finishCutShortCalls(run: RunState, status: RunResult.Status) {
        run.events.unansweredToolCalls().forEach { call ->
            val result = emitter.emit { id, at -> cutShortToolResult(call, call.cutShortByRunEnd(status), id, at) }
            history += toolResultMessage(call.callId, result.resultText)
        }
    }

    private suspend fun openRun(userMessage: String, settings: RunSettings) {
        val attachments = resolvePromptAttachments(userMessage, environment)
        history += userMessage(userMessage, attachments)
        emitter.emit { id, at ->
            AgentEvent.RunStarted(id, at, userMessage, settings, attachments)
        }
    }

    private fun emitRunFinished(run: RunState, result: RunResult) {
        emitter.emit { id, at ->
            AgentEvent.RunFinished(
                sequenceId = id,
                timestampMillis = at,
                status = result.status,
                finalMessage = result.finalMessage,
                usage = run.usage,
                turnsUsed = run.turnsUsed,
                elapsed = run.elapsed,
                error = result.error?.let(AgentEvent.RunFinished.Error::from),
            )
        }
    }

    private suspend fun runLoop(run: RunState): RunResult.Status {
        while (true) {
            coroutineContext.ensureActive()
            val response = takeTurn(run)
            val outcome = turnOutcome(run, response)
            if (outcome != null) {
                return run.decide(outcome)
            }
            for (call in response.message.toolCalls) {
                coroutineContext.ensureActive()
                executeCall(run, call)
            }
        }
    }

    private fun turnOutcome(run: RunState, response: ChatResponse): RunResult.Status? {
        val finishReason = response.finishReason
        val toolCalls = response.message.toolCalls
        return when {
            finishReason == FinishReason.STOP && toolCalls.isEmpty() -> {
                run.finalMessage = response.message.text
                RunResult.Status.COMPLETED
            }

            finishReason == FinishReason.TOOL_CALLS && toolCalls.isNotEmpty() ->
                if (run.turnsUsed >= RunBudgets.MAX_TURNS) RunResult.Status.TURNS_EXHAUSTED else null

            else -> {
                run.failure = IllegalStateException("Model response ended with finish_reason '$finishReason'")
                RunResult.Status.ERROR
            }
        }
    }

    private suspend fun takeTurn(run: RunState): ChatResponse {
        emitter.emit { id, at -> AgentEvent.LlmCallStarted(id, at, turn = run.turnsUsed + 1) }
        val response = retryTransientFailures(
            backoffs = RETRY_BACKOFFS,
            onRetry = { cause, attempt, backoff ->
                emitter.emit { id, at ->
                    AgentEvent.LlmCallRetried(id, at, cause.message ?: cause.toString(), attempt, backoff)
                }
            },
        ) { client.chat.send(run.chatSettings, history.toList()) }
        run.turnsUsed++
        run.usage += response.usage
        run.lastCallPromptTokens = response.usage.promptTokens
        history += response.message
        run.events += emitter.emit { id, at ->
            AgentEvent.LlmCallFinished(id, at, response.message, response.usage, response.finishReason)
        }
        emitter.emit { id, at ->
            AgentEvent.BudgetUpdated(
                sequenceId = id,
                timestampMillis = at,
                turnsUsed = run.turnsUsed,
                turnsRemaining = RunBudgets.MAX_TURNS - run.turnsUsed,
                elapsed = run.elapsed,
            )
        }
        return response
    }

    private suspend fun executeCall(run: RunState, call: ToolCall) {
        run.events += emitter.emit { id, at ->
            AgentEvent.ToolCallStarted(id, at, call.id, call.function.name, call.function.arguments)
        }
        val context = ToolContext(environment, run.settings, run.chatSettings, history.toList(), call)
        val execution = registry.execute(call, context)
        history += toolResultMessage(call.id, execution.content)
        run.events += emitter.emit { id, at ->
            AgentEvent.ToolCallFinished(
                sequenceId = id,
                timestampMillis = at,
                callId = call.id,
                resultText = execution.content.asText,
                outcome = execution.outcome,
                duration = execution.duration,
                truncated = execution.truncated,
                media = execution.content.asLoggedMedia,
            )
        }
    }

    internal fun spawnChild(
        name: String,
        type: String,
        settings: RunSettings,
    ): Agent {
        val childHarness = harness.subagents.getValue(type).harness
        val session = SessionState.Fresh(parent = sessionId, depth = depth + 1, startingSettings = settings)

        val listener = eventListener.subagentListener(name, session.id)
        emitter.emit { id, at -> AgentEvent.SubagentSpawned(id, at, name, session.id, type) }
        return Agent(
            harness = childHarness,
            client = client,
            environment = environment,
            eventListener = listener,
            session = session,
        )
    }

    internal suspend fun loadChild(name: String, sessionId: String, type: String?): Agent? {
        val events = eventListener.storedEventsFor(sessionId) ?: return null
        if (type == null) {
            throw SubagentRevivalException(
                "subagent '$name' was spawned without a type " +
                    "and cannot be loaded — spawn a fresh subagent instead.",
            )
        }
        val childHarness = harness.subagents[type]?.harness ?: throw SubagentRevivalException(
            "subagent '$name' was spawned as type '$type', which the harness does not declare. " +
                "Declared types: ${harness.subagents.keys.ifEmpty { setOf("(none)") }.joinToString(", ")}.",
        )
        val session = restoredSession(events, childHarness)
        check(session.depth == depth + 1) {
            "the stored log for subagent '$name' records depth ${session.depth}, expected ${depth + 1}."
        }
        return Agent(
            harness = childHarness,
            client = client,
            environment = environment,
            eventListener = eventListener.subagentListener(name, sessionId),
            session = session,
        )
    }

    private inner class RunState(val settings: RunSettings, val loop: CompletableJob) {

        val chatSettings = ChatSettings(settings.model, settings.reasoningEffort, tools = toolDefinitions)

        val start = TimeSource.Monotonic.markNow()

        val ended: CompletableJob = Job()

        var decided: RunResult.Status? = null

        var turnsUsed: Int = 0
        var usage: ChatUsage = ChatUsage.ZERO
        var lastCallPromptTokens: Int? = null
        var finalMessage: String? = null
        var failure: Exception? = null

        val events: MutableList<AgentEvent> = mutableListOf()

        val elapsed: Duration
            get() = start.elapsedNow()

        fun decide(status: RunResult.Status): RunResult.Status = status.also { decided = it }
    }

    public companion object {

        public fun load(
            events: List<AgentEvent>,
            harness: Harness,
            client: AiRouterClient,
            environment: ExecutionEnvironment,
            eventListener: AgentEventListener = NoOpAgentEventListener,
        ): Agent = Agent(harness, client, environment, eventListener, restoredSession(events, harness))
    }
}

private val logger: Logger = LoggerFactory.getLogger(Agent::class.java)

private class RunStoppedException : CancellationException("The run was stopped.")

private fun CancellationException.isRunStopped(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.any { it is RunStoppedException }

public suspend fun Agent.subagentBySessionId(sessionId: String): Agent? = subagents.childBySessionId(sessionId)

public suspend fun Agent.loadedSubagentBySessionId(sessionId: String): Agent? =
    subagents.loadedChildBySessionId(sessionId)

private fun AgentEventListener.subagentListener(name: String, sessionId: String): AgentEventListener = try {
    listenerForSubagent(name, sessionId)
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
    NoOpAgentEventListener
}
