package com.assistant.tools.process

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.PrintWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque

private const val OUTPUT_RING_SIZE = 500   // lines kept per process

class ManagedProcess(
    val id: String,
    val command: String,
    val process: Process,
    val stdin: PrintWriter
) {
    val outputRing = LinkedBlockingDeque<String>(OUTPUT_RING_SIZE)
    @Volatile var finished = false
    @Volatile var exitCode: Int? = null
    val readerThread: Thread = Thread({
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (outputRing.size >= OUTPUT_RING_SIZE) outputRing.pollFirst()
                outputRing.addLast(line)
            }
        }
        finished = true
        exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
    }, "proc-$id-reader").also { it.isDaemon = true; it.start() }
}

class ProcessTool : ToolPort, Closeable {
    override val name = "process"
    override val description = "Manage long-running background processes (dev servers, watchers, etc.). Commands: process_start, process_get_output, process_write, process_kill, process_list, process_wait"

    private val processes = ConcurrentHashMap<String, ManagedProcess>()

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "process_start",
            description = "Start a background process and assign it an ID",
            params = listOf(
                ParamSpec("id", "string", "Unique name for this process (e.g. 'server', 'watcher')"),
                ParamSpec("command", "string", "Shell command to run"),
                ParamSpec("cwd", "string", "Working directory (default: home)", required = false)
            )
        ),
        CommandSpec(
            name = "process_get_output",
            description = "Get recent output lines from a running process",
            params = listOf(
                ParamSpec("id", "string", "Process ID"),
                ParamSpec("lines", "integer", "Max lines to return (default: 50)", required = false)
            )
        ),
        CommandSpec(
            name = "process_write",
            description = "Write text to a process's stdin (e.g. answer a prompt)",
            params = listOf(
                ParamSpec("id", "string", "Process ID"),
                ParamSpec("input", "string", "Text to send (newline appended automatically)")
            )
        ),
        CommandSpec(
            name = "process_kill",
            description = "Kill a running process",
            params = listOf(ParamSpec("id", "string", "Process ID"))
        ),
        CommandSpec(
            name = "process_list",
            description = "List all managed processes with their status",
            params = emptyList()
        ),
        CommandSpec(
            name = "process_wait",
            description = "Wait for a process to finish (blocks up to timeout)",
            params = listOf(
                ParamSpec("id", "string", "Process ID"),
                ParamSpec("timeout_ms", "integer", "Max wait in milliseconds (default: 10000)", required = false)
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "process_start" -> {
            val id = call.arguments["id"] as? String
                ?: return Observation.Error("process_start: 'id' is required")
            val command = call.arguments["command"] as? String
                ?: return Observation.Error("process_start: 'command' is required")
            val cwd = (call.arguments["cwd"] as? String)
                ?.replace("~", System.getProperty("user.home"))
                ?: System.getProperty("user.home")
            startProcess(id, command, cwd)
        }
        "process_get_output" -> {
            val id = call.arguments["id"] as? String
                ?: return Observation.Error("process_get_output: 'id' is required")
            val lines = call.arguments["lines"]?.toString()?.toIntOrNull() ?: 50
            getOutput(id, lines)
        }
        "process_write" -> {
            val id = call.arguments["id"] as? String
                ?: return Observation.Error("process_write: 'id' is required")
            val input = call.arguments["input"] as? String
                ?: return Observation.Error("process_write: 'input' is required")
            writeInput(id, input)
        }
        "process_kill" -> {
            val id = call.arguments["id"] as? String
                ?: return Observation.Error("process_kill: 'id' is required")
            killProcess(id)
        }
        "process_list" -> listProcesses()
        "process_wait" -> {
            val id = call.arguments["id"] as? String
                ?: return Observation.Error("process_wait: 'id' is required")
            val timeout = call.arguments["timeout_ms"]?.toString()?.toLongOrNull() ?: 10_000L
            waitProcess(id, timeout)
        }
        else -> Observation.Error("Unknown process command: ${call.name}")
    }

    private fun startProcess(id: String, command: String, cwd: String): Observation {
        processes[id]?.let { old ->
            runCatching { old.process.destroyForcibly() }
        }
        return runCatching {
            val pb = ProcessBuilder("/bin/sh", "-c", command)
                .directory(File(cwd))
                .redirectErrorStream(true)
            val p = pb.start()
            val writer = PrintWriter(p.outputStream.bufferedWriter())
            val mp = ManagedProcess(id, command, p, writer)
            processes[id] = mp
            Observation.Success("Started process '$id' (PID ${p.pid()}): $command")
        }.getOrElse { Observation.Error("Failed to start process: ${it.message}") }
    }

    private fun getOutput(id: String, maxLines: Int): Observation {
        val mp = processes[id] ?: return Observation.Error("No process with id '$id'")
        val lines = mp.outputRing.toList().takeLast(maxLines)
        val status = if (mp.finished) " [exited: ${mp.exitCode}]" else " [running]"
        return Observation.Success(lines.joinToString("\n").ifBlank { "(no output yet)" } + "\n$status")
    }

    private fun writeInput(id: String, input: String): Observation {
        val mp = processes[id] ?: return Observation.Error("No process with id '$id'")
        if (mp.finished) return Observation.Error("Process '$id' has already exited")
        return runCatching {
            mp.stdin.println(input)
            mp.stdin.flush()
            Observation.Success("Wrote to '$id'")
        }.getOrElse { Observation.Error("Write failed: ${it.message}") }
    }

    private fun killProcess(id: String): Observation {
        val mp = processes.remove(id) ?: return Observation.Error("No process with id '$id'")
        runCatching { mp.stdin.close() }
        mp.process.destroyForcibly()
        return Observation.Success("Killed process '$id'")
    }

    private fun listProcesses(): Observation {
        if (processes.isEmpty()) return Observation.Success("(no managed processes)")
        val rows = processes.values.joinToString("\n") { mp ->
            val status = if (mp.finished) "exited(${mp.exitCode})" else "running(${mp.process.pid()})"
            "${mp.id}: $status — ${mp.command}"
        }
        return Observation.Success(rows)
    }

    private suspend fun waitProcess(id: String, timeoutMs: Long): Observation =
        withContext(Dispatchers.IO) {
            val mp = processes[id] ?: return@withContext Observation.Error("No process with id '$id'")
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!mp.finished && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            if (!mp.finished) Observation.Error("Timed out waiting for '$id' after ${timeoutMs}ms")
            else Observation.Success("Process '$id' finished with exit code ${mp.exitCode}")
        }

    override fun close() {
        processes.values.forEach { runCatching { it.process.destroyForcibly() } }
        processes.clear()
    }
}
