package codes.momo.agent.server.storage

import codes.momo.agent.AgentEvent
import codes.momo.agent.repairInterruptedRun
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.io.IOException
import java.nio.file.Path

internal fun SessionStore.repairTornRun(id: String, timestampMillis: Long): List<AgentEvent> {
    val openRun = reading(id) {
        logFile(id).openRun()?.map { Json.decodeFromString<AgentEvent>(it.json) }
    } ?: return emptyList()
    val repairs = repairInterruptedRun(openRun, timestampMillis)
    try {
        EventLogWriter(this, id).use { log -> repairs.forEach(log::onEvent) }
    } catch (failure: IOException) {
        throw EventLogFailedException(failure)
    }
    return repairs
}

internal fun openRunOf(linesNewestFirst: Sequence<LogLine>): List<LogLine>? {
    val tail = mutableListOf<LogLine>()
    val boundary = linesNewestFirst.onEach { tail += it }.firstOrNull { it.type in RUN_BOUNDARIES }
    return tail.asReversed().takeIf { boundary?.type == RUN_STARTED }
}

private fun Path.openRun(): List<LogLine>? = readingBackwards { lines ->
    val parsed = lines.filter { it.isNotBlank() }
        .mapIndexedNotNull { indexFromEnd, line -> parseUnlessTorn(indexFromEnd, line) }
    openRunOf(parsed)
}

private fun parseUnlessTorn(indexFromEnd: Int, line: String): LogLine? = try {
    parseLogLine(line)
} catch (failure: SerializationException) {
    if (indexFromEnd == 0) null else throw failure
}

private inline fun <reified T : AgentEvent> storedType(): String = serializer<T>().descriptor.serialName

private val RUN_STARTED: String = storedType<AgentEvent.RunStarted>()

private val RUN_BOUNDARIES: Set<String> = setOf(RUN_STARTED, storedType<AgentEvent.RunFinished>())
