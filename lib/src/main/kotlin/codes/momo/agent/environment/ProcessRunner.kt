package codes.momo.agent.environment

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal suspend fun runProcess(
    command: List<String>,
    workingDirectory: Path? = null,
    timeout: Duration,
): ExecResult {
    require(command.isNotEmpty()) { "command must not be empty." }
    return withContext(Dispatchers.IO) {
        val process = ProcessBuilder(command).directory(workingDirectory?.toFile()).start()
        process.outputStream.closeQuietly()
        ProcessOutput(process).use { output ->
            val exitedInTime = try {
                output.drainWhile(timeout) { process.isAlive }
            } finally {
                if (process.isAlive) {
                    withContext(NonCancellable) { terminateProcessTree(process.toHandle(), output) }
                }
            }
            output.readAvailable()
            val stdout = output.stdout
            val stderr = output.stderr
            if (exitedInTime) {
                ExecResult.Completed(process.exitValue(), stdout.text, stderr.text, stdout.truncated, stderr.truncated)
            } else {
                ExecResult.TimedOut(stdout.text, stderr.text, stdout.truncated, stderr.truncated)
            }
        }
    }
}

private suspend fun terminateProcessTree(root: ProcessHandle, output: ProcessOutput) {
    val targets = linkedSetOf(root)
    targets.addAll(root.descendants().toList())
    val signalled = targets.filter { it.destroy() }
    output.drainWhile(TERMINATION_GRACE) { signalled.any { it.isAlive } }
    if (root.isAlive) targets.addAll(root.descendants().toList())
    targets.filter { it.isAlive }.forEach { it.destroyForcibly() }
}

internal fun runProcessBlocking(
    command: List<String>,
    workingDirectory: Path? = null,
    timeout: Duration,
): ExecResult = runBlocking { runProcess(command, workingDirectory = workingDirectory, timeout = timeout) }

private val TERMINATION_GRACE = 2.seconds
private val DRAIN_POLL_INTERVAL = 10.milliseconds

private class ProcessOutput(private val process: Process) : Closeable {
    val stdout = CapturedStream(process.inputStream)
    val stderr = CapturedStream(process.errorStream)

    suspend fun drainWhile(timeout: Duration, running: () -> Boolean): Boolean = withTimeoutOrNull(timeout) {
        while (running()) {
            currentCoroutineContext().ensureActive()
            if (!readAvailable()) delay(DRAIN_POLL_INTERVAL)
        }
    } != null

    fun readAvailable(): Boolean = stdout.readAvailable() or stderr.readAvailable()

    override fun close() {
        process.inputStream.closeQuietly()
        process.errorStream.closeQuietly()
    }
}

private class CapturedStream(private val stream: InputStream) {
    private val bytes = ByteArrayOutputStream()
    private val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val text: String get() = bytes.toString(Charsets.UTF_8)
    var truncated: Boolean = false
        private set

    fun readAvailable(): Boolean {
        try {
            val available = stream.available()
            var remaining = available
            while (remaining > 0) {
                val read = stream.read(buffer, 0, minOf(remaining, buffer.size))
                if (read <= 0) break
                val kept = minOf(read, ExecutionEnvironment.MAX_CAPTURED_BYTES - bytes.size())
                bytes.write(buffer, 0, kept)
                if (kept < read) truncated = true
                remaining -= read
            }
            return remaining < available
        } catch (_: IOException) {
            return false
        }
    }
}

private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
    }
}
