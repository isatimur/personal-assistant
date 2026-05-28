package com.assistant.tools.exec

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.PrintWriter

private const val SENTINEL = "__PYEXEC_DONE_9e4f__"
private const val MAX_OUTPUT = 15_000
private const val DEFAULT_TIMEOUT_MS = 30_000L

/**
 * Persistent Python REPL. Variables, imports, and definitions accumulate across calls —
 * identical to OpenHands' IPython execution environment.
 */
class PythonExecTool(
    private val pythonBin: String = "python3",
    private val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS
) : ToolPort, Closeable {
    override val name = "python"
    override val description = "Persistent Python REPL with session state. Variables and imports persist across calls. Commands: python_exec(code), python_reset()"

    private val mutex = Mutex()
    private var process: Process? = null
    private var stdin: PrintWriter? = null
    private var stdout: BufferedReader? = null

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "python_exec",
            description = "Execute Python code in the persistent session. Variables and imports persist between calls.",
            params = listOf(
                ParamSpec("code", "string", "Python code to execute"),
                ParamSpec("timeout_ms", "integer", "Timeout in milliseconds (default: $DEFAULT_TIMEOUT_MS)", required = false)
            )
        ),
        CommandSpec(
            name = "python_reset",
            description = "Restart the Python session, clearing all variables and imports",
            params = emptyList()
        ),
        CommandSpec(
            name = "python_install",
            description = "Install a Python package via pip",
            params = listOf(ParamSpec("package", "string", "Package name to install (e.g. 'numpy', 'requests==2.31.0')"))
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "python_exec" -> {
            val code = call.arguments["code"] as? String
                ?: return Observation.Error("python_exec: 'code' is required")
            val timeout = call.arguments["timeout_ms"]?.toString()?.toLongOrNull() ?: defaultTimeoutMs
            mutex.withLock { execCode(code, timeout) }
        }
        "python_reset" -> mutex.withLock {
            withContext(Dispatchers.IO) { resetSession() }
            Observation.Success("Python session reset.")
        }
        "python_install" -> {
            val pkg = call.arguments["package"] as? String
                ?: return Observation.Error("python_install: 'package' is required")
            mutex.withLock { execCode("import subprocess; subprocess.check_call(['$pythonBin', '-m', 'pip', 'install', '$pkg'])", 120_000) }
        }
        else -> Observation.Error("Unknown python command: ${call.name}")
    }

    private suspend fun execCode(code: String, timeoutMs: Long): Observation = withContext(Dispatchers.IO) {
        ensureRunning()
        val writer = stdin ?: return@withContext Observation.Error("Python not running")
        val reader = stdout ?: return@withContext Observation.Error("Python not running")

        // Wrap multi-line code in exec() so session state is preserved
        val escaped = code.replace("\\", "\\\\").replace("\"\"\"", "\\\"\\\"\\\"")
        writer.println("exec(\"\"\"$escaped\"\"\", globals())")
        writer.println("print('$SENTINEL')")
        writer.flush()

        val output = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (!reader.ready()) { Thread.sleep(10); continue }
                val line = reader.readLine() ?: break
                if (line == SENTINEL) break
                output.appendLine(line)
                if (output.length > MAX_OUTPUT) {
                    output.append("\n[truncated]")
                    while (System.currentTimeMillis() < deadline) {
                        if (!reader.ready()) { Thread.sleep(10); continue }
                        val l = reader.readLine() ?: break
                        if (l == SENTINEL) break
                    }
                    break
                }
            }
        } catch (e: Exception) {
            return@withContext Observation.Error("Python read error: ${e.message}")
        }

        Observation.Success(output.toString().trimEnd().ifBlank { "(no output)" })
    }

    private fun ensureRunning() {
        if (process?.isAlive == true) return
        startSession()
    }

    private fun startSession() {
        val p = ProcessBuilder(pythonBin, "-u", "-q", "-i")
            .redirectErrorStream(true)
            .start()
        process = p
        stdin = PrintWriter(p.outputStream.bufferedWriter())
        stdout = BufferedReader(InputStreamReader(p.inputStream))
        val writer = stdin!!; val reader = stdout!!
        // Prime the session and drain the banner
        writer.println("import sys; sys.ps1=''; sys.ps2=''")
        writer.println("print('$SENTINEL')")
        writer.flush()
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (!reader.ready()) { Thread.sleep(10); continue }
            val line = reader.readLine() ?: break
            if (line == SENTINEL) break
        }
    }

    private fun resetSession() {
        runCatching { stdin?.close() }
        runCatching { process?.destroyForcibly() }
        process = null; stdin = null; stdout = null
        startSession()
    }

    override fun close() {
        runCatching { stdin?.close() }
        runCatching { process?.destroyForcibly() }
    }
}
