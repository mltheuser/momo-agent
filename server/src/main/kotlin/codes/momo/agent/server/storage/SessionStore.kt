package codes.momo.agent.server.storage

import codes.momo.agent.AgentEvent
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.useLines

internal class SessionStore(dataDir: Path) {

    private val sessionsDir: Path = dataDir.resolve("sessions")

    fun sessionIds(): List<String> =
        if (sessionsDir.isDirectory()) {
            sessionsDir.listDirectoryEntries()
                .filter { it.resolve(EVENTS_FILE).isRegularFile() }
                .map { it.fileName.toString() }
        } else {
            emptyList()
        }

    fun readSessionStarted(id: String): AgentEvent.SessionStarted = reading(id) {
        val line = logFile(id).useLines { lines -> lines.firstOrNull { it.isNotBlank() } }
        decodeLogLineAs(line.orEmpty())
    }

    fun readEvents(id: String): List<AgentEvent> = reading(id) {
        val events = logFile(id).readLogLines<AgentEvent> { Json.decodeFromString(it) }
        if (events.firstOrNull() !is AgentEvent.SessionStarted) {
            throw CorruptSessionException(id, "the log does not begin with a session_started event")
        }
        events
    }

    fun readLines(id: String): List<LogLine> = reading(id) { logFile(id).readLogLines(::parseLogLine) }

    fun lastWrittenMillis(id: String): Long = reading(id) { logFile(id).getLastModifiedTime().toMillis() }

    fun rewriteLog(id: String, lines: List<String>) {
        replaceAtomically(logFile(id), lines.joinToString(separator = "\n", postfix = "\n"))
    }

    // The log goes first: a folder without one is no session, whatever else it still holds.
    fun delete(id: String) {
        val directory = logFile(id).parent
        if (!directory.isDirectory()) {
            return
        }
        Files.deleteIfExists(logFile(id))
        directory.listDirectoryEntries().forEach(Files::deleteIfExists)
        Files.deleteIfExists(directory)
    }

    /** What a creation or deletion cut short by a kill left behind. */
    fun foldersWithoutLog(): List<String> =
        if (sessionsDir.isDirectory()) {
            sessionsDir.listDirectoryEntries()
                .filter { it.isDirectory() && !it.resolve(EVENTS_FILE).isRegularFile() }
                .map { it.name }
        } else {
            emptyList()
        }

    inline fun <T> reading(id: String, read: () -> T): T = try {
        read()
    } catch (_: NoSuchFileException) {
        throw UnknownSessionException(id)
    } catch (failure: IOException) {
        throw CorruptSessionException(id, failure.message, failure)
    } catch (failure: SerializationException) {
        throw CorruptSessionException(id, failure.message, failure)
    }

    fun logFile(id: String): Path = sessionsDir.resolve(id).resolve(EVENTS_FILE)
}

internal fun SessionStore.readEventsOrNull(id: String): List<AgentEvent>? = try {
    readEvents(id)
} catch (_: UnknownSessionException) {
    null
}

internal inline fun <T> SessionStore.ifReadable(read: SessionStore.() -> T): T? = try {
    read()
} catch (_: UnknownSessionException) {
    null
} catch (_: CorruptSessionException) {
    null
}

internal fun SessionStore.pathTo(started: AgentEvent.SessionStarted): List<String> {
    val ancestry = mutableListOf(started.sessionId)
    var parent = started.parent
    while (parent != null) {
        if (parent in ancestry) {
            throw CorruptSessionException(started.sessionId, "its parent chain is a cycle")
        }
        ancestry += parent
        parent = readSessionStarted(parent).parent
    }
    return ancestry.asReversed()
}

private const val EVENTS_FILE = "events.jsonl"
