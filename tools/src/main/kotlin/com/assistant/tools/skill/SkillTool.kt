package com.assistant.tools.skill

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import com.assistant.workspace.SkillType
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit

class SkillTool(private val workspace: WorkspaceLoader) : ToolPort {

    private val maxOutputChars = 10_000
    private val truncationSuffix = "\n[truncated]"

    override val name = "skill"
    override val description = "Browse and execute skills. Use skill_list to see all, skill_view to read, skill_run to execute scripts."

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "skill_list",
            description = "List all available skills with names, types (prose/executable), and descriptions",
            params = emptyList()
        ),
        CommandSpec(
            name = "skill_view",
            description = "View the full content or script source of a named skill",
            params = listOf(
                ParamSpec("skill_name", "string", "Exact name of the skill to view")
            )
        ),
        CommandSpec(
            name = "skill_run",
            description = "Execute an executable skill (.sh or .py) directly. Prose skills cannot be run.",
            params = listOf(
                ParamSpec("skill_name", "string", "Exact name of the executable skill to run"),
                ParamSpec("env", "string", "Optional JSON object of env vars, e.g. {\"TARGET\":\"prod\"}", required = false)
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "skill_list" -> skillList()
        "skill_view" -> {
            val skillName = call.arguments["skill_name"]?.toString()
                ?: return Observation.Error("Missing 'skill_name'")
            skillView(skillName)
        }
        "skill_run" -> {
            val skillName = call.arguments["skill_name"]?.toString()
                ?: return Observation.Error("Missing 'skill_name'")
            skillRun(skillName, call.arguments["env"]?.toString())
        }
        else -> Observation.Error("Unknown skill command: ${call.name}")
    }

    private suspend fun skillList(): Observation {
        val entries = workspace.loadSkillManifest()
        if (entries.isEmpty()) return Observation.Success("No skills available.")
        val text = entries.joinToString("\n") { "- ${it.name} [${it.type.name.lowercase()}]: ${it.description}" }
        return Observation.Success(text)
    }

    private suspend fun skillView(skillName: String): Observation {
        val entry = workspace.loadSkillManifest().find { it.name.equals(skillName, ignoreCase = true) }
            ?: return Observation.Error("Skill not found: $skillName")
        return withContext(Dispatchers.IO) {
            val file = File(workspace.workspaceDir, "skills/${entry.fileName}")
            guardPath(file, workspace.workspaceDir)
                ?: return@withContext Observation.Error("Skill file path is invalid")
            val content = if (entry.fileName.endsWith(".md")) stripFrontmatter(file.readText()) else file.readText()
            Observation.Success(content)
        }
    }

    private fun guardPath(file: File, base: File): Unit? =
        if (file.canonicalPath.startsWith(base.canonicalPath + File.separator)) Unit else null

    private fun stripFrontmatter(text: String): String {
        if (!text.startsWith("---")) return text
        val end = text.indexOf("\n---", 3)
        return if (end < 0) text else text.substring(end + 4).trimStart()
    }

    private suspend fun skillRun(skillName: String, envJson: String?): Observation {
        if (skillName.contains("..") || skillName.contains("/")) {
            return Observation.Error("Invalid skill name '$skillName': path traversal not allowed")
        }
        val entry = workspace.loadSkillManifest().find { it.name.equals(skillName, ignoreCase = true) }
            ?: return Observation.Error("Skill not found: $skillName")
        if (entry.type != SkillType.EXECUTABLE) {
            return Observation.Error("'$skillName' is a prose skill and cannot be run directly. Use skill_view to read it.")
        }
        val envVars = parseEnvJson(envJson)
            ?: return Observation.Error("Invalid env JSON: $envJson")

        return withContext(Dispatchers.IO) {
            val file = File(workspace.workspaceDir, "skills/${entry.fileName}")
            guardPath(file, workspace.workspaceDir)
                ?: return@withContext Observation.Error("Skill file path is invalid")
            runCatching {
                val interpreter = if (entry.fileName.endsWith(".py")) "python3" else "/bin/bash"
                val pb = ProcessBuilder(interpreter, file.absolutePath)
                    .redirectErrorStream(true)
                pb.environment().putAll(envVars)
                val process = pb.start()
                val completed = process.waitFor(120, TimeUnit.SECONDS)
                if (!completed) {
                    process.destroyForcibly()
                    return@runCatching Observation.Error("Skill '$skillName' timed out after 120s")
                }
                val rawOutput = process.inputStream.bufferedReader().readText()
                val output = if (rawOutput.length > maxOutputChars)
                    rawOutput.take(maxOutputChars - truncationSuffix.length) + truncationSuffix
                else rawOutput
                if (process.exitValue() == 0) Observation.Success(output.ifBlank { "(no output)" })
                else Observation.Error("Skill '$skillName' exited with code ${process.exitValue()}:\n$output")
            }.getOrElse { Observation.Error("Failed to run skill '$skillName': ${it.message}") }
        }
    }

    private fun parseEnvJson(json: String?): Map<String, String>? {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            Json.parseToJsonElement(json)
                .jsonObject
                .mapValues { (_, v) -> v.jsonPrimitive.content }
        }.getOrElse { return null }
    }
}
