package com.assistant.tools.skill

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class SkillTool(private val workspace: WorkspaceLoader) : ToolPort {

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
            val content = if (entry.fileName.endsWith(".md")) stripFrontmatter(file.readText()) else file.readText()
            Observation.Success(content)
        }
    }

    private fun stripFrontmatter(text: String): String {
        if (!text.startsWith("---")) return text
        val end = text.indexOf("\n---", 3)
        return if (end < 0) text else text.substring(end + 4).trimStart()
    }

    // skill_run is implemented in Task 4
    @Suppress("UNUSED_PARAMETER")
    private suspend fun skillRun(skillName: String, envJson: String?): Observation =
        Observation.Error("skill_run not yet implemented")
}
