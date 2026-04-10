package com.assistant.tools.memory

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.*

class MemoryTool(private val port: TypedMemoryPort) : ToolPort {

    override val name = "memory"
    override val description = "Manage long-term typed memory files. Use to remember facts, preferences, project context, and external references across sessions."

    override fun commands() = listOf(
        CommandSpec(
            name = "memory_view",
            description = "Read the full contents of a memory file by its exact filename. Use when you already know the filename; use memory_search to find files by keyword.",
            params = listOf(ParamSpec("filename", "string", "Filename in ~/.assistant/, e.g. user_profile.md"))
        ),
        CommandSpec(
            name = "memory_create",
            description = "Save a new memory file. Types: user (about the user), feedback (behavior guidance), project (ongoing work), reference (external system pointers)",
            params = listOf(
                ParamSpec("filename", "string", "Filename ending in .md, e.g. user_profile.md"),
                ParamSpec("name", "string", "Short human-readable title"),
                ParamSpec("description", "string", "One-line description used in the index"),
                ParamSpec("type", "string", "One of: user, feedback, project, reference"),
                ParamSpec("body", "string", "Full Markdown content of the memory")
            )
        ),
        CommandSpec(
            name = "memory_update",
            description = "Update an existing memory file's content",
            params = listOf(
                ParamSpec("filename", "string", "Filename of the memory to update"),
                ParamSpec("body", "string", "New Markdown content"),
                ParamSpec("name", "string", "Updated title (optional)", required = false),
                ParamSpec("description", "string", "Updated index description (optional)", required = false)
            )
        ),
        CommandSpec(
            name = "memory_delete",
            description = "Delete a memory file and remove it from the index",
            params = listOf(ParamSpec("filename", "string", "Filename to delete"))
        ),
        CommandSpec(
            name = "memory_rename",
            description = "Rename a memory file and update the index",
            params = listOf(
                ParamSpec("from", "string", "Current filename"),
                ParamSpec("to", "string", "New filename (must end in .md)")
            )
        ),
        CommandSpec(
            name = "memory_search",
            description = "Search memory files by keyword, optionally filtered by type",
            params = listOf(
                ParamSpec("query", "string", "Search keyword"),
                ParamSpec("type", "string", "Filter by type: user, feedback, project, reference (optional)", required = false)
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "memory_view" -> {
            val filename = call.arguments["filename"] as? String
                ?: return Observation.Error("Missing required parameter: filename")
            val memory = port.view(filename)
                ?: return Observation.Error("Memory file not found: $filename")
            Observation.Success(formatMemory(memory))
        }

        "memory_create" -> {
            val filename = call.arguments["filename"] as? String
                ?: return Observation.Error("Missing required parameter: filename")
            val name = call.arguments["name"] as? String
                ?: return Observation.Error("Missing required parameter: name")
            val description = call.arguments["description"] as? String
                ?: return Observation.Error("Missing required parameter: description")
            val typeStr = call.arguments["type"] as? String
                ?: return Observation.Error("Missing required parameter: type")
            val type = parseType(typeStr)
                ?: return Observation.Error("Invalid type: $typeStr. Must be one of: user, feedback, project, reference")
            val body = call.arguments["body"] as? String
                ?: return Observation.Error("Missing required parameter: body")
            runCatching {
                port.create(TypedMemory(filename, name, description, type, body))
                Observation.Success("Created memory file: $filename")
            }.getOrElse { Observation.Error(it.message ?: "Failed to create memory file") }
        }

        "memory_update" -> {
            val filename = call.arguments["filename"] as? String
                ?: return Observation.Error("Missing required parameter: filename")
            val existing = port.view(filename)
                ?: return Observation.Error("Memory file not found: $filename")
            val body = call.arguments["body"] as? String
                ?: return Observation.Error("Missing required parameter: body")
            val name = call.arguments["name"] as? String ?: existing.name
            val description = call.arguments["description"] as? String ?: existing.description
            runCatching {
                port.update(existing.copy(name = name, description = description, body = body))
                Observation.Success("Updated memory file: $filename")
            }.getOrElse { Observation.Error(it.message ?: "Failed to update memory file") }
        }

        "memory_delete" -> {
            val filename = call.arguments["filename"] as? String
                ?: return Observation.Error("Missing required parameter: filename")
            runCatching {
                port.delete(filename)
                Observation.Success("Deleted memory file: $filename")
            }.getOrElse { Observation.Error(it.message ?: "Failed to delete memory file") }
        }

        "memory_rename" -> {
            val from = call.arguments["from"] as? String
                ?: return Observation.Error("Missing required parameter: from")
            val to = call.arguments["to"] as? String
                ?: return Observation.Error("Missing required parameter: to")
            runCatching {
                port.rename(from, to)
                Observation.Success("Renamed memory file: $from → $to")
            }.getOrElse { Observation.Error(it.message ?: "Failed to rename memory file") }
        }

        "memory_search" -> {
            val query = call.arguments["query"] as? String
                ?: return Observation.Error("Missing required parameter: query")
            val typeFilterStr = call.arguments["type"] as? String
            val typeFilter = if (typeFilterStr != null) {
                parseType(typeFilterStr)
                    ?: return Observation.Error("Invalid type: $typeFilterStr. Must be one of: user, feedback, project, reference")
            } else null
            val results = port.search(query, typeFilter)
            if (results.isEmpty()) {
                Observation.Success("No memory files found matching: $query")
            } else {
                val summary = results.joinToString("\n\n") { m ->
                    val snippet = m.body.take(100).replace("\n", " ")
                    "**${m.name}** (${m.type.name.lowercase()}) — ${m.description}\n$snippet..."
                }
                Observation.Success("Found ${results.size} memory file(s):\n\n$summary")
            }
        }

        else -> Observation.Error(
            "Unknown memory command: ${call.name}. " +
            "Valid commands: memory_view, memory_create, memory_update, memory_delete, memory_rename, memory_search"
        )
    }

    private fun formatMemory(m: TypedMemory): String = buildString {
        appendLine("# ${m.name}")
        appendLine("**File:** ${m.filename} | **Type:** ${m.type.name.lowercase()}")
        appendLine("**Description:** ${m.description}")
        appendLine()
        append(m.body)
    }

    private fun parseType(s: String): MemoryType? =
        runCatching { MemoryType.valueOf(s.uppercase()) }.getOrNull()
}
