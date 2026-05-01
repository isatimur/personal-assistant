package com.assistant.agent

import com.assistant.domain.Session
import com.assistant.ports.ChatMessage
import com.assistant.ports.EnginePlugin
import com.assistant.ports.LlmPort
import com.assistant.ports.MemoryPort
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.logging.Logger

class SkillExtractionPlugin(
    private val llm: LlmPort,
    private val memory: MemoryPort,
    private val workspace: WorkspaceLoader,
    private val scope: CoroutineScope
) : EnginePlugin {

    private val logger = Logger.getLogger(SkillExtractionPlugin::class.java.name)

    override val name = "skill-extraction"

    override suspend fun onResponse(session: Session, text: String, steps: Int) {
        if (steps <= 1) return
        scope.launch {
            withContext(NonCancellable) {
                runCatching { tryExtract(session) }
                    .onFailure { logger.warning("Skill extraction failed for session ${session.id}: ${it.message}") }
            }
        }
    }

    private suspend fun tryExtract(session: Session) {
        val history = memory.history(session.id, 6)
        val existingSkills = workspace.loadSkillManifest().map { it.name }

        val conversation = history.joinToString("\n") { msg ->
            val role = if (msg.sender == "assistant") "ASSISTANT" else "USER"
            "$role: ${msg.text.take(300)}"
        }
        val existingList = if (existingSkills.isEmpty()) "(none)" else existingSkills.joinToString(", ")

        val prompt = buildString {
            appendLine("Here is a recent assistant conversation where tools were used:")
            appendLine()
            appendLine(conversation)
            appendLine()
            appendLine("Existing skills: $existingList")
            appendLine()
            appendLine("Was the approach above novel, non-trivial, and reusable — and NOT already covered by an existing skill?")
            appendLine("If YES, output the skill in EXACTLY this format:")
            appendLine("name: snake_case_name")
            appendLine("description: one sentence")
            appendLine("triggers: phrase1, phrase2")
            appendLine("body:")
            appendLine("  - step 1")
            appendLine("  - step 2")
            appendLine()
            appendLine("If NO, output exactly: NO_SKILL")
        }

        val response = llm.complete(listOf(ChatMessage("user", prompt)))

        if (response.trim() == "NO_SKILL" || response.isBlank()) return

        val draft = parseSkillDraft(response) ?: run {
            logger.warning("Skill extraction: could not parse LLM response for session ${session.id}")
            return
        }

        if (existingSkills.any { it.equals(draft.name, ignoreCase = true) }) return

        workspace.saveSkill(
            name = draft.name,
            description = draft.description,
            triggers = draft.triggers,
            body = draft.body
        )
        logger.info("Extracted and saved skill: ${draft.name}")
    }

    private data class NewSkillDraft(
        val name: String,
        val description: String,
        val triggers: List<String>,
        val body: String
    )

    private fun parseSkillDraft(response: String): NewSkillDraft? {
        var name = ""
        var description = ""
        var triggers = listOf<String>()
        val bodyLines = mutableListOf<String>()
        var inBody = false

        for (line in response.lines()) {
            when {
                line.startsWith("name:") && !inBody -> name = line.removePrefix("name:").trim()
                line.startsWith("description:") && !inBody -> description = line.removePrefix("description:").trim()
                line.startsWith("triggers:") && !inBody -> {
                    triggers = line.removePrefix("triggers:").trim()
                        .split(",").map { it.trim() }.filter { it.isNotBlank() }
                }
                line.startsWith("body:") && !inBody -> inBody = true
                inBody && line.isNotBlank() -> bodyLines.add(line.trimStart())
                inBody && line.isBlank() -> { /* skip blank lines in body */ }
            }
        }

        if (name.isBlank()) return null
        return NewSkillDraft(name, description, triggers, bodyLines.joinToString("\n"))
    }
}
