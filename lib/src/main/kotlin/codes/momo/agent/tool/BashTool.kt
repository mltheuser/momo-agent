package codes.momo.agent.tool

import ai.router.sdk.schema.Description
import codes.momo.agent.environment.ExecResult
import codes.momo.agent.environment.Privilege
import kotlinx.serialization.Serializable
import kotlin.time.Duration

@Serializable
internal data class BashArgs(
    @Description("The bash command to run.")
    val command: String,
    @Serializable(with = CommandTimeout::class)
    @Description(
        "Time before shutdown starts, ${CommandTimeout.FORMAT}. " +
            "Set it well above what you expect; finishing early costs nothing.",
    )
    val timeout: Duration,
)

internal class BashTool(spec: ToolSpec, workspacePath: String, privilege: Privilege) : Tool<BashArgs>(
    spec = spec,
    description = bashDescription(workspacePath, privilege),
    argsSerializer = BashArgs.serializer(),
) {

    override suspend fun execute(args: BashArgs, context: ToolContext): ToolResult {
        val result = context.environment.exec(listOf("bash", "-c", args.command), args.timeout)
        return when (result) {
            is ExecResult.Completed ->
                ToolResult.Success("exit code: ${result.exitCode}\n" + result.formatStreams())

            is ExecResult.TimedOut ->
                ToolResult.TimedOut(
                    "the command exceeded its timeout of ${args.timeout}. Detached or elevated processes may still " +
                        "be running. Check what changed and why it ran long before repeating it.\n" +
                        "Output captured (unflushed output may be missing):\n" +
                        result.formatStreams(),
                )
        }
    }

    private fun ExecResult.formatStreams(): String =
        section("stderr", stderr, stderrTruncated) + section("stdout", stdout, stdoutTruncated)

    private fun section(label: String, content: String, truncated: Boolean): String {
        val header = if (truncated) "$label (truncated)" else label
        return when {
            content.isEmpty() -> "$header: (empty)\n"
            content.endsWith("\n") -> "$header:\n$content"
            else -> "$header:\n$content\n"
        }
    }
}

private fun bashDescription(workspacePath: String, privilege: Privilege): String {
    val rights = when (privilege) {
        Privilege.ROOT -> """
            Commands already run as root, so there is nothing to elevate and reaching for `sudo` only
            wastes a call — a permission-shaped failure here is never a privilege problem.
        """.trimIndent()

        Privilege.PASSWORDLESS_SUDO -> """
            Assume commands run as an unprivileged user, but `sudo` works without a password: when a
            command needs root, prefix the command with `sudo`.
        """.trimIndent()

        Privilege.UNPRIVILEGED -> """
            Assume commands run as an unprivileged user with no way up: `sudo` will not work. Treat a
            permission error as a real ceiling — report it instead of working around it.
        """.trimIndent()
    }
    val contract = """
        Each call is a fresh shell: a directory change, exported variable, or shell function from one
        call is gone by the next, and the working directory is back at the workspace root. Chain
        dependent steps into a single command with `&&`.

        On timeout, the shell and its known descendants are asked to terminate, then survivors are
        force-killed after a short grace period. A timeout is an error with the output captured so far.
        On normal shell exit the call returns without stopping background processes, but their stdout
        and stderr are closed. Redirect BOTH streams to a file or /dev/null for long-running jobs.
    """.trimIndent()
    return listOf(
        "Runs a bash command (via `bash -c`) from the workspace root, $workspacePath.",
        rights,
        contract,
    ).joinToString("\n\n")
}
