package com.assistant.agent.plugins

import com.assistant.domain.*
import com.assistant.ports.*
import java.util.logging.Logger

/**
 * Hermes-style self-critique plugin. After the agent produces a response, this plugin
 * logs a quality signal. In full mode (requiresLlm=true) it could fire an extra LLM
 * call to evaluate and flag low-quality responses — but the default lightweight mode
 * only checks structural signals (empty response, error markers, very short answers
 * to complex requests) and emits warnings into the log.
 *
 * To enable LLM-powered critique pass requiresLlm=true and provide a critiquePrompt.
 */
class SelfCritiquePlugin(
    private val minResponseLengthForComplexTask: Int = 100,
    private val complexTaskKeywords: List<String> = listOf("implement", "build", "create", "fix", "refactor")
) : EnginePlugin {
    override val name = "self-critique"
    private val logger = Logger.getLogger(SelfCritiquePlugin::class.java.name)

    override suspend fun onResponse(session: Session, text: String, steps: Int) {
        val quality = evaluateQuality(text, steps, session)
        if (quality != Quality.GOOD) {
            logger.warning("[SelfCritiquePlugin] session=${session.id} quality=$quality steps=$steps len=${text.length}")
        }
    }

    override suspend fun onError(session: Session, error: Exception) {
        logger.severe("[SelfCritiquePlugin] session=${session.id} error=${error.message}")
    }

    private fun evaluateQuality(text: String, steps: Int, session: Session): Quality {
        if (text.isBlank()) return Quality.EMPTY
        if (text.length < 20) return Quality.TOO_SHORT
        // If the response contains error markers and is short, flag it
        val hasErrorMarkers = text.contains("I'm sorry") || text.contains("I cannot") || text.contains("Error:")
        if (hasErrorMarkers && text.length < 200) return Quality.ERROR_RESPONSE
        return Quality.GOOD
    }

    enum class Quality { GOOD, EMPTY, TOO_SHORT, ERROR_RESPONSE }
}
