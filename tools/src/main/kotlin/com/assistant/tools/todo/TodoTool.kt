package com.assistant.tools.todo

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class TodoItem(val id: Int, val text: String, val done: Boolean = false)

class TodoTool(todoFile: String = "${System.getProperty("user.home")}/.assistant/todos.json") : ToolPort {
    override val name = "todo"
    override val description = "Persistent task/todo list. Commands: todo_read, todo_add, todo_done, todo_delete, todo_write"

    private val file = File(todoFile.replace("~", System.getProperty("user.home")))
    private val mutex = Mutex()
    private val json = Json { prettyPrint = true }

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "todo_read",
            description = "Read all todo items",
            params = emptyList()
        ),
        CommandSpec(
            name = "todo_add",
            description = "Add a new todo item",
            params = listOf(ParamSpec("text", "string", "Todo item text"))
        ),
        CommandSpec(
            name = "todo_done",
            description = "Mark a todo item as done by ID",
            params = listOf(ParamSpec("id", "integer", "Todo item ID"))
        ),
        CommandSpec(
            name = "todo_delete",
            description = "Delete a todo item by ID",
            params = listOf(ParamSpec("id", "integer", "Todo item ID"))
        ),
        CommandSpec(
            name = "todo_write",
            description = "Replace the entire todo list with the given items (for bulk updates)",
            params = listOf(ParamSpec("items", "string", "Newline-separated list of todo items"))
        )
    )

    override suspend fun execute(call: ToolCall): Observation = mutex.withLock {
        runCatching {
            when (call.name) {
                "todo_read" -> {
                    val items = load()
                    if (items.isEmpty()) return@runCatching Observation.Success("(no todos)")
                    Observation.Success(items.joinToString("\n") { item ->
                        val check = if (item.done) "[x]" else "[ ]"
                        "${item.id}. $check ${item.text}"
                    })
                }
                "todo_add" -> {
                    val text = (call.arguments["text"] as? String)?.trim()
                        ?: return@runCatching Observation.Error("todo_add: 'text' is required")
                    val items = load()
                    val nextId = (items.maxOfOrNull { it.id } ?: 0) + 1
                    save(items + TodoItem(nextId, text))
                    Observation.Success("Added todo #$nextId: $text")
                }
                "todo_done" -> {
                    val id = call.arguments["id"]?.toString()?.toIntOrNull()
                        ?: return@runCatching Observation.Error("todo_done: 'id' is required")
                    val items = load()
                    val updated = items.map { if (it.id == id) it.copy(done = true) else it }
                    if (updated == items) return@runCatching Observation.Error("todo_done: item #$id not found")
                    save(updated)
                    Observation.Success("Marked #$id as done")
                }
                "todo_delete" -> {
                    val id = call.arguments["id"]?.toString()?.toIntOrNull()
                        ?: return@runCatching Observation.Error("todo_delete: 'id' is required")
                    val items = load()
                    val filtered = items.filter { it.id != id }
                    if (filtered.size == items.size) return@runCatching Observation.Error("todo_delete: item #$id not found")
                    save(filtered)
                    Observation.Success("Deleted todo #$id")
                }
                "todo_write" -> {
                    val raw = (call.arguments["items"] as? String) ?: ""
                    val newItems = raw.lines()
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .mapIndexed { i, text -> TodoItem(i + 1, text) }
                    save(newItems)
                    Observation.Success("Wrote ${newItems.size} todo(s)")
                }
                else -> Observation.Error("Unknown todo command: ${call.name}")
            }
        }.getOrElse { Observation.Error(it.message ?: "Todo error") }
    }

    private fun load(): List<TodoItem> {
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<TodoItem>>(file.readText())
        }.getOrDefault(emptyList())
    }

    private fun save(items: List<TodoItem>) {
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(items))
    }
}
