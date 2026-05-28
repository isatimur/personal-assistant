package com.assistant.tools.docker

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import java.io.File
import java.util.concurrent.TimeUnit

class DockerTool(
    private val timeoutSeconds: Long = 60,
    private val maxOutputChars: Int = 20_000
) : ToolPort {
    override val name = "docker"
    override val description = "Container operations. Commands: docker_run, docker_exec, docker_ps, docker_build, docker_pull, docker_stop, docker_logs, docker_images"

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "docker_run",
            description = "Run a command inside a Docker container (ephemeral)",
            params = listOf(
                ParamSpec("image", "string", "Docker image name"),
                ParamSpec("command", "string", "Command to run inside the container"),
                ParamSpec("volumes", "string", "Volume mounts as 'host:container' pairs separated by commas", required = false),
                ParamSpec("env", "string", "Environment variables as 'KEY=VALUE' pairs separated by commas", required = false),
                ParamSpec("workdir", "string", "Working directory inside the container", required = false),
                ParamSpec("remove", "boolean", "Auto-remove container after run (default: true)", required = false)
            )
        ),
        CommandSpec(
            name = "docker_exec",
            description = "Execute a command in an already-running container",
            params = listOf(
                ParamSpec("container", "string", "Container name or ID"),
                ParamSpec("command", "string", "Command to execute")
            )
        ),
        CommandSpec(
            name = "docker_ps",
            description = "List containers",
            params = listOf(
                ParamSpec("all", "boolean", "Include stopped containers (default: false)", required = false)
            )
        ),
        CommandSpec(
            name = "docker_build",
            description = "Build a Docker image from a Dockerfile",
            params = listOf(
                ParamSpec("path", "string", "Build context directory path"),
                ParamSpec("tag", "string", "Image tag (e.g. 'myapp:latest')"),
                ParamSpec("dockerfile", "string", "Dockerfile path relative to context (default: Dockerfile)", required = false)
            )
        ),
        CommandSpec(
            name = "docker_pull",
            description = "Pull a Docker image",
            params = listOf(ParamSpec("image", "string", "Image name to pull"))
        ),
        CommandSpec(
            name = "docker_stop",
            description = "Stop a running container",
            params = listOf(ParamSpec("container", "string", "Container name or ID"))
        ),
        CommandSpec(
            name = "docker_logs",
            description = "Get logs from a container",
            params = listOf(
                ParamSpec("container", "string", "Container name or ID"),
                ParamSpec("lines", "integer", "Number of tail lines (default: 100)", required = false)
            )
        ),
        CommandSpec(
            name = "docker_images",
            description = "List local Docker images",
            params = emptyList()
        )
    )

    override suspend fun execute(call: ToolCall): Observation = runCatching {
        when (call.name) {
            "docker_run" -> {
                val image = call.arguments["image"] as? String
                    ?: return@runCatching Observation.Error("docker_run: 'image' is required")
                val command = call.arguments["command"] as? String
                    ?: return@runCatching Observation.Error("docker_run: 'command' is required")
                val volumes = (call.arguments["volumes"] as? String)
                    ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
                val envVars = (call.arguments["env"] as? String)
                    ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
                val workdir = call.arguments["workdir"] as? String
                val remove = call.arguments["remove"]?.toString()?.lowercase() != "false"

                val args = buildList {
                    add("docker"); add("run")
                    if (remove) add("--rm")
                    volumes.forEach { v -> add("-v"); add(v) }
                    envVars.forEach { e -> add("-e"); add(e) }
                    if (workdir != null) { add("-w"); add(workdir) }
                    add(image)
                    addAll(command.split(" "))
                }
                shell(args)
            }
            "docker_exec" -> {
                val container = call.arguments["container"] as? String
                    ?: return@runCatching Observation.Error("docker_exec: 'container' is required")
                val command = call.arguments["command"] as? String
                    ?: return@runCatching Observation.Error("docker_exec: 'command' is required")
                shell(listOf("docker", "exec", container) + command.split(" "))
            }
            "docker_ps" -> {
                val all = call.arguments["all"]?.toString()?.lowercase() == "true"
                val args = buildList { add("docker"); add("ps"); add("--format"); add("table {{.ID}}\t{{.Image}}\t{{.Status}}\t{{.Names}}"); if (all) add("-a") }
                shell(args)
            }
            "docker_build" -> {
                val path = (call.arguments["path"] as? String)?.replace("~", System.getProperty("user.home"))
                    ?: return@runCatching Observation.Error("docker_build: 'path' is required")
                val tag = call.arguments["tag"] as? String
                    ?: return@runCatching Observation.Error("docker_build: 'tag' is required")
                val dockerfile = call.arguments["dockerfile"] as? String
                val args = buildList {
                    add("docker"); add("build"); add("-t"); add(tag)
                    if (dockerfile != null) { add("-f"); add(dockerfile) }
                    add(path)
                }
                shell(args, timeoutOverride = 300)
            }
            "docker_pull" -> {
                val image = call.arguments["image"] as? String
                    ?: return@runCatching Observation.Error("docker_pull: 'image' is required")
                shell(listOf("docker", "pull", image), timeoutOverride = 120)
            }
            "docker_stop" -> {
                val container = call.arguments["container"] as? String
                    ?: return@runCatching Observation.Error("docker_stop: 'container' is required")
                shell(listOf("docker", "stop", container))
            }
            "docker_logs" -> {
                val container = call.arguments["container"] as? String
                    ?: return@runCatching Observation.Error("docker_logs: 'container' is required")
                val lines = call.arguments["lines"]?.toString()?.toIntOrNull() ?: 100
                shell(listOf("docker", "logs", "--tail", lines.toString(), container))
            }
            "docker_images" -> shell(listOf("docker", "images", "--format", "table {{.Repository}}\t{{.Tag}}\t{{.Size}}\t{{.ID}}"))
            else -> Observation.Error("Unknown docker command: ${call.name}")
        }
    }.getOrElse { Observation.Error(it.message ?: "Docker error") }

    private fun shell(args: List<String>, timeoutOverride: Long? = null): Observation {
        val timeout = timeoutOverride ?: timeoutSeconds
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        val completed = p.waitFor(timeout, TimeUnit.SECONDS)
        if (!completed) { p.destroyForcibly(); return Observation.Error("Docker command timed out after ${timeout}s") }
        val out = p.inputStream.bufferedReader().readText().trimEnd()
        val truncated = if (out.length > maxOutputChars) out.take(maxOutputChars) + "\n[truncated]" else out
        return if (p.exitValue() == 0) Observation.Success(truncated.ifBlank { "(no output)" })
        else Observation.Error("Exit ${p.exitValue()}: $truncated")
    }
}
