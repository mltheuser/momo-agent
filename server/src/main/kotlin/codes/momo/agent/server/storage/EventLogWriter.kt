package codes.momo.agent.server.storage

import codes.momo.agent.AgentEvent
import codes.momo.agent.AgentEventListener
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories

/** A session that starts through this writer gets its metadata file first, titled [titleIfStarted]. */
internal class EventLogWriter(
    private val store: SessionStore,
    private var sessionId: String?,
    private val titleIfStarted: String? = null,
) : AgentEventListener, AutoCloseable {

    private var writer: BufferedWriter? = null

    @Volatile
    var failure: IOException? = null
        private set

    @Synchronized
    override fun onEvent(event: AgentEvent) {
        if (failure != null) {
            return
        }
        try {
            val target = writer ?: openWriter(event).also { writer = it }
            target.write(encodeLogLine(event))
            target.newLine()
            target.flush()
        } catch (appendFailure: IOException) {
            failure = appendFailure
        }
    }

    @Synchronized
    override fun close() {
        try {
            writer?.close()
        } finally {
            writer = null
        }
        failure?.let { throw it }
    }

    private fun openWriter(event: AgentEvent): BufferedWriter {
        if (event is AgentEvent.SessionStarted) {
            sessionId = event.sessionId
            val title = checkNotNull(titleIfStarted) { "session ${event.sessionId} starts without a title" }
            store.writeMetadata(event.sessionId, SessionMetadata(title, SessionSelection.startingWith(event.settings)))
        }
        val id = checkNotNull(sessionId) { "a fresh session's first event must be SessionStarted, got: $event" }
        val file = store.logFile(id)
        file.parent.createDirectories()
        file.dropTornTail()
        return Files.newBufferedWriter(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
