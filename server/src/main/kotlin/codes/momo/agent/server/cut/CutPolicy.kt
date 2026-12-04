package codes.momo.agent.server.cut

import codes.momo.agent.AgentEvent
import codes.momo.agent.server.storage.InvalidRewindPointException

internal fun List<AgentEvent>.lastSurvivorOfCutFrom(sessionId: String, firstDeletedSequenceId: Long): Long {
    val named = firstOrNull { it.sequenceId == firstDeletedSequenceId }
        ?: throw InvalidRewindPointException(
            "Session $sessionId has no event with sequence ID $firstDeletedSequenceId to cut from.",
        )
    if (named !is AgentEvent.RunStarted) {
        throw InvalidRewindPointException(
            "Sequence ID $firstDeletedSequenceId names an event that is not a user message (run_started) in " +
                "session $sessionId's log; a rewind cuts from a user message.",
        )
    }
    return last { it.sequenceId < firstDeletedSequenceId }.sequenceId
}
