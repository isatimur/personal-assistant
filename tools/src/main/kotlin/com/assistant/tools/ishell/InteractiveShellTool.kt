package com.assistant.tools.ishell

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.TimeUnit

private const val SENTINEL = "__SHELL_DONE_7f3a9c__"
private const val MAX_OUTPUT = 20_000

/**
 * Persistent bash session. Unlike ShellTool (one shot per call), this keeps a single
 * bash process alive so cwd changes, exports, and variable assignments accumulate.
 */
class InteractiveShellTool(
    private val workDir: String = System.getProperty("user.home"),
    private val timeoutSeconds: Long = 30,
    private val env: Map<String, String> = emptyMap()
) : ToolPort, Closeable {
    override val name = "ishell"
    override val description = "Stateful bash session. cwd/env/aliases persist across calls. Commands: ishell_run(command), ishell_reset()"

    @Volatile private var process: Process? = null
    @Volatile private var stdin: PrintWriter? = null
    @Volatile private var stdout: BufferedReader? = null

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "ishell_run",
            description = "Run a command in the persistent shell session (cwd, exports, and variables persist)",
            params = listOf(
                ParamSpec("command", "string", "Shell command to run"),
                ParamSpec("timeout", "integer", "Timeout in seconds (default: ${timeoutSeconds})", required = false)
            )
        ),
        CommandSpec(
            name = "ishell_reset",
            description = "Kill and restart the shell session (clears all state)",
            params = emptyList()
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "ishell_run" -> {
            val cmd = call.arguments["command"] as? String
                ?: return Observation.Error("ishell_run: 'command' is required")
            val timeout = call.arguments["timeout"]?.toString()?.toLongOrNull() ?: timeoutSeconds
            runCommand(cmd, timeout)
        }
        "ishell_reset" -> {
            withContext(Dispatchers.IO) { resetSession() }
            Observation.Success("Shell session reset.")
        }
        else -> Observation.Error("Unknown ishell command: ${call.name}")
    }

    private suspend fun runCommand(command: String, timeout: Long): Observation = withContext(Dispatchers.IO) {
        ensureRunning()
        val writer = stdin ?: return@withContext Observation.Error("Shell not running")
        val reader = stdout ?: return@withContext Observation.Error("Shell not running")

        // Write command followed by sentinel echo so we know when output ends
        writer.println(command)
        writer.println("echo \"$SENTINEL:\$?\"")
        writer.flush()

        val output = StringBuilder()
        val deadline = System.currentTimeMillis() + timeout * 1000
        var exitCode = 0

        try {
            while (System.currentTimeMillis() < deadline) {
                if (!reader.ready()) {
                    Thread.sleep(10)
                    continue
                }
                val line = reader.readLine() ?: break
                if (line.startsWith("$SENTINEL:")) {
                    exitCode = line.removePrefix("$SENTINEL:").trim().toIntOrNull() ?: 0
                    break
                }
                output.appendLine(line)
                if (output.length > MAX_OUTPUT) {
                    output.append("\n[truncated]")
                    // drain until sentinel
                    while (System.currentTimeMillis() < deadline) {
                        val l = reader.readLine() ?: break
                        if (l.startsWith("$SENTINEL:")) { exitCode = l.removePrefix("$SENTINEL:").trim().toIntOrNull() ?: 0; break }
                    }
                    break
                }
            }
        } catch (e: Exception) {
            return@withContext Observation.Error("Shell read error: ${e.message}")
        }

        val result = output.toString().trimEnd()
        if (exitCode != 0 && result.isBlank()) Observation.Error("Exit $exitCode")
        else if (exitCode != 0) Observation.Success("$result\n[exit $exitCode]")
        else Observation.Success(result.ifBlank { "(no output)" })
    }

    private fun ensureRunning() {
        if (process?.isAlive == true) return
        startSession()
    }

    private fun startSession() {
        val pb = ProcessBuilder("/bin/bash", "--norc", "--noprofile")
            .directory(File(workDir.replace("~", System.getProperty("user.home"))))
            .redirectErrorStream(true)
        pb.environment().putAll(env)
        val p = pb.start()
        process = p
        stdin = PrintWriter(p.outputStream.bufferedWriter())
        stdout = BufferedReader(InputStreamReader(p.inputStream))
        // Silence the prompt
        val writer = stdin!!
        writer.println("PS1=''")
        writer.println("PS2=''")
        writer.println("echo \"$SENTINEL:0\"")
        writer.flush()
        // Drain startup output
        val reader = stdout!!
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (!reader.ready()) { Thread.sleep(10); continue }
            val line = reader.readLine() ?: break
            if (line.startsWith("$SENTINEL:")) break
        }
    }

    private fun resetSession() {
        runCatching { stdin?.close() }
        runCatching { process?.destroyForcibly()?.waitFor(3, TimeUnit.SECONDS) }
        process = null; stdin = null; stdout = null
        startSession()
    }

    override fun close() {
        runCatching { stdin?.close() }
        runCatching { process?.destroyForcibly() }
    }
}
