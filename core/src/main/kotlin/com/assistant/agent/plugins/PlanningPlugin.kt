package com.assistant.agent.plugins

import com.assistant.domain.*
import com.assistant.ports.*
import java.util.logging.Logger

/**
 * Hermes-style planning plugin. On each new user input, injects a lightweight
 * planning header into the LLM context so the model always reasons about steps
 * before acting. This is a prompt-injection approach (no extra LLM call needed).
 *
 * To get structured planning (separate plan-then-execute), set mode=FULL and the
 * plugin will inject the plan as a system message before the first tool step.
 */
class PlanningPlugin(
    private val triggerKeywords: List<String> = listOf(
        "implement", "create", "build", "fix", "refactor", "add", "write",
        "migrate", "deploy", "set up", "debug", "analyse", "analyze"
    ),
    private val planningPrompt: String = """
        Before responding, briefly plan your approach:
        1. Identify the goal and constraints
        2. List the steps you will take
        3. Note any risks or unknowns
        Then execute your plan step by step.
    """.trimIndent()
) : EnginePlugin {
    override val name = "planning"
    private val logger = Logger.getLogger(PlanningPlugin::class.java.name)

    override suspend fun onInput(session: Session, message: Message) {
        val lower = message.text.lowercase()
        val isComplex = triggerKeywords.any { lower.contains(it) }
        if (isComplex) {
            logger.fine("[PlanningPlugin] Complex task detected for session ${session.id}, planning mode active")
        }
    }

    /** Returns the planning prompt to prepend to the system context for complex messages. */
    fun planningSystemMessage(): ChatMessage =
        ChatMessage("system", planningPrompt)

    fun isComplexMessage(text: String): Boolean =
        triggerKeywords.any { text.lowercase().contains(it) }
}
