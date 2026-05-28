package com.assistant.agent.plugins

import com.assistant.domain.*
import com.assistant.ports.EnginePlugin
import kotlinx.serialization.json.*
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap


/**
 * Records agent trajectories (input → tool calls → response) as newline-delimited JSON.
 * Each line in the output file is a JSON array representing one complete interaction.
 * Files rotate daily: trajectories/trajectory-YYYY-MM-DD.jsonl
 */
class TrajectoryPlugin(private val outputDir: File) : EnginePlugin {
    override val name = "trajectory"

    private val inFlight = ConcurrentHashMap<String, MutableList<JsonObject>>()

    override suspend fun onInput(session: Session, message: Message) {
        inFlight[session.id] = mutableListOf(
            buildJsonObject {
                put("type", "input")
                put("session_id", session.id)
                put("user_id", session.userId)
                put("role", message.sender)
                put("content", message.text)
                put("ts", System.currentTimeMillis())
            }
        )
    }

    override suspend fun beforeTool(session: Session, call: ToolCall) {
        inFlight[session.id]?.add(buildJsonObject {
            put("type", "tool_call")
            put("tool", call.name)
            put("args", buildJsonObject {
                call.arguments.forEach { (k, v) -> put(k, v.toString()) }
            })
        })
    }

    override suspend fun afterTool(session: Session, call: ToolCall, result: Observation, durationMs: Long) {
        val text = when (result) {
            is Observation.Success -> result.result.take(500)
            is Observation.Error -> "error: ${result.message}"
        }
        inFlight[session.id]?.add(buildJsonObject {
            put("type", "tool_result")
            put("tool", call.name)
            put("result", text)
            put("duration_ms", durationMs)
        })
    }

    override suspend fun onResponse(session: Session, text: String, steps: Int) {
        val steps_ = inFlight.remove(session.id) ?: return
        steps_.add(buildJsonObject {
            put("type", "response")
            put("content", text.take(2000))
            put("steps", steps)
        })
        flush(steps_)
    }

    override suspend fun onError(session: Session, error: Exception) {
        inFlight.remove(session.id)
    }

    private fun flush(steps: List<JsonObject>) = runCatching {
        outputDir.mkdirs()
        val file = File(outputDir, "trajectory-${LocalDate.now()}.jsonl")
        file.appendText(JsonArray(steps).toString() + "\n")
    }
}
