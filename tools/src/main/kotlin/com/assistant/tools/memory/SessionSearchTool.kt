package com.assistant.tools.memory

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.CommandSpec
import com.assistant.ports.MemoryPort
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import java.time.Instant

/**
 * Exposes the agent's own memory store as a searchable tool.
 * Lets the LLM recall facts and past conversation chunks via FTS5.
 */
class SessionSearchTool(
    private val memory: MemoryPort,
    private val userId: String
) : ToolPort {
    override val name = "session_search"
    override val description = "Search and browse your own memory: past conversations, facts, and session history"

    override fun commands() = listOf(
        CommandSpec(
            name = "memory_search",
            description = "Full-text search across past conversation summaries and saved facts",
            params = listOf(
                ParamSpec("query", "string", "Search terms"),
                ParamSpec("limit", "integer", "Max results to return (default: 10)", required = false)
            )
        ),
        CommandSpec(
            name = "memory_sessions",
            description = "List recent conversation sessions with message count and last-active time",
            params = listOf(
                ParamSpec("limit", "integer", "Max sessions (default: 20)", required = false)
            )
        ),
        CommandSpec(
            name = "memory_facts",
            description = "Show all saved facts about the user",
            params = emptyList()
        )
    )

    override suspend fun execute(call: ToolCall): Observation = runCatching {
        when (call.name) {
            "memory_search" -> {
                val query = call.arguments["query"] as? String
                    ?: return@runCatching Observation.Error("memory_search: 'query' is required")
                val limit = call.arguments["limit"]?.toString()?.toIntOrNull() ?: 10
                val results = memory.search(userId, query, limit)
                if (results.isEmpty()) Observation.Success("No matching memory found for: $query")
                else Observation.Success(results.joinToString("\n---\n"))
            }

            "memory_sessions" -> {
                val limit = call.arguments["limit"]?.toString()?.toIntOrNull() ?: 20
                val sessions = memory.listSessions(limit)
                if (sessions.isEmpty()) return@runCatching Observation.Success("No sessions recorded yet.")
                val lines = sessions.joinToString("\n") { s ->
                    val time = Instant.ofEpochMilli(s.lastActivity)
                    "• ${s.sessionId}  (${s.messageCount} messages, last: $time)"
                }
                Observation.Success(lines)
            }

            "memory_facts" -> {
                val facts = memory.facts(userId)
                if (facts.isEmpty()) Observation.Success("No facts saved yet.")
                else Observation.Success(facts.joinToString("\n") { "• $it" })
            }

            else -> Observation.Error("Unknown command: ${call.name}")
        }
    }.getOrElse { Observation.Error(it.message ?: "Unknown error") }
}
