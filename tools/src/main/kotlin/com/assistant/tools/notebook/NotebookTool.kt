package com.assistant.tools.notebook

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.TimeUnit

class NotebookTool : ToolPort {
    override val name = "notebook"
    override val description = "Jupyter notebook operations: read, edit cells, add cells, delete cells, execute. Commands: notebook_read, notebook_add_cell, notebook_edit_cell, notebook_delete_cell, notebook_run"

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "notebook_read",
            description = "Read a Jupyter notebook, showing all cells with their outputs",
            params = listOf(
                ParamSpec("path", "string", "Path to the .ipynb file"),
                ParamSpec("max_output_chars", "integer", "Max chars per cell output (default: 500)", required = false)
            )
        ),
        CommandSpec(
            name = "notebook_add_cell",
            description = "Add a new cell to a notebook",
            params = listOf(
                ParamSpec("path", "string", "Path to the .ipynb file"),
                ParamSpec("cell_type", "string", "Cell type: 'code' or 'markdown'"),
                ParamSpec("source", "string", "Cell content"),
                ParamSpec("position", "integer", "Insert at this index (default: append)", required = false)
            )
        ),
        CommandSpec(
            name = "notebook_edit_cell",
            description = "Replace the source of an existing cell by index",
            params = listOf(
                ParamSpec("path", "string", "Path to the .ipynb file"),
                ParamSpec("index", "integer", "Cell index (0-based)"),
                ParamSpec("source", "string", "New cell source content")
            )
        ),
        CommandSpec(
            name = "notebook_delete_cell",
            description = "Delete a cell by index",
            params = listOf(
                ParamSpec("path", "string", "Path to the .ipynb file"),
                ParamSpec("index", "integer", "Cell index (0-based)")
            )
        ),
        CommandSpec(
            name = "notebook_run",
            description = "Execute a notebook in place using jupyter nbconvert (requires Jupyter to be installed)",
            params = listOf(
                ParamSpec("path", "string", "Path to the .ipynb file"),
                ParamSpec("timeout", "integer", "Cell execution timeout in seconds (default: 60)", required = false)
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = runCatching {
        when (call.name) {
            "notebook_read" -> {
                val path = resolve(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("notebook_read: 'path' is required"))
                val maxOut = call.arguments["max_output_chars"]?.toString()?.toIntOrNull() ?: 500
                readNotebook(path, maxOut)
            }
            "notebook_add_cell" -> {
                val path = resolve(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("notebook_add_cell: 'path' is required"))
                val cellType = call.arguments["cell_type"] as? String ?: "code"
                val source = call.arguments["source"] as? String
                    ?: return@runCatching Observation.Error("notebook_add_cell: 'source' is required")
                val pos = call.arguments["position"]?.toString()?.toIntOrNull()
                modifyNotebook(path) { cells ->
                    val cell = buildCell(cellType, source)
                    if (pos != null) cells.toMutableList().also { it.add(pos.coerceIn(0, it.size), cell) }
                    else cells + cell
                }
            }
            "notebook_edit_cell" -> {
                val path = resolve(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("notebook_edit_cell: 'path' is required"))
                val idx = call.arguments["index"]?.toString()?.toIntOrNull()
                    ?: return@runCatching Observation.Error("notebook_edit_cell: 'index' is required")
                val source = call.arguments["source"] as? String
                    ?: return@runCatching Observation.Error("notebook_edit_cell: 'source' is required")
                modifyNotebook(path) { cells ->
                    if (idx < 0 || idx >= cells.size) throw IndexOutOfBoundsException("Cell index $idx out of range (${cells.size} cells)")
                    cells.toMutableList().also { list ->
                        val old = list[idx].jsonObject
                        list[idx] = JsonObject(old.toMutableMap().apply {
                            put("source", JsonArray(source.lines().mapIndexed { i, l ->
                                JsonPrimitive(if (i < source.lines().size - 1) "$l\n" else l)
                            }))
                            put("outputs", JsonArray(emptyList()))
                            put("execution_count", JsonNull)
                        })
                    }
                }
            }
            "notebook_delete_cell" -> {
                val path = resolve(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("notebook_delete_cell: 'path' is required"))
                val idx = call.arguments["index"]?.toString()?.toIntOrNull()
                    ?: return@runCatching Observation.Error("notebook_delete_cell: 'index' is required")
                modifyNotebook(path) { cells ->
                    if (idx < 0 || idx >= cells.size) throw IndexOutOfBoundsException("Cell index $idx out of range")
                    cells.filterIndexed { i, _ -> i != idx }
                }
            }
            "notebook_run" -> {
                val path = resolve(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("notebook_run: 'path' is required"))
                val timeout = call.arguments["timeout"]?.toString()?.toIntOrNull() ?: 60
                runNotebook(path, timeout)
            }
            else -> Observation.Error("Unknown notebook command: ${call.name}")
        }
    }.getOrElse { Observation.Error(it.message ?: "Notebook error") }

    private fun readNotebook(path: String, maxOut: Int): Observation {
        val nb = loadNotebook(path)
        val cells = nb["cells"]?.jsonArray ?: return Observation.Error("No cells in notebook")
        val sb = StringBuilder("Notebook: $path (${cells.size} cells)\n\n")
        cells.forEachIndexed { i, cell ->
            val obj = cell.jsonObject
            val type = obj["cell_type"]?.jsonPrimitive?.content ?: "?"
            val src = obj["source"]?.jsonArray?.joinToString("") { it.jsonPrimitive.content } ?: ""
            sb.appendLine("[$i] $type")
            sb.appendLine(src.take(2_000))
            val outputs = obj["outputs"]?.jsonArray ?: emptyList<JsonElement>()
            if (outputs.isNotEmpty()) {
                sb.appendLine("  → output:")
                outputs.forEach { out ->
                    val o = out.jsonObject
                    val text = when {
                        o.containsKey("text") -> o["text"]!!.jsonArray.joinToString("") { it.jsonPrimitive.content }
                        o.containsKey("traceback") -> o["traceback"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                        else -> o.toString()
                    }
                    sb.appendLine("    " + text.take(maxOut).replace("\n", "\n    "))
                }
            }
            sb.appendLine()
        }
        return Observation.Success(sb.toString().trimEnd())
    }

    private fun modifyNotebook(path: String, transform: (List<JsonElement>) -> List<JsonElement>): Observation {
        val nb = loadNotebook(path).toMutableMap()
        val cells = (nb["cells"]?.jsonArray ?: JsonArray(emptyList())).toMutableList()
        nb["cells"] = JsonArray(transform(cells))
        File(path).writeText(json.encodeToString(JsonObject(nb)))
        return Observation.Success("Updated notebook: $path")
    }

    private fun buildCell(type: String, source: String): JsonObject {
        val lines = source.lines()
        val srcArray = JsonArray(lines.mapIndexed { i, l -> JsonPrimitive(if (i < lines.size - 1) "$l\n" else l) })
        return buildJsonObject {
            put("cell_type", type)
            put("metadata", JsonObject(emptyMap()))
            put("source", srcArray)
            if (type == "code") {
                put("outputs", JsonArray(emptyList()))
                put("execution_count", JsonNull)
            }
        }
    }

    private fun runNotebook(path: String, timeout: Int): Observation {
        val p = ProcessBuilder(
            "jupyter", "nbconvert", "--to", "notebook",
            "--execute", "--inplace",
            "--ExecutePreprocessor.timeout=$timeout",
            path
        ).redirectErrorStream(true).start()
        val done = p.waitFor((timeout + 30).toLong(), TimeUnit.SECONDS)
        if (!done) { p.destroyForcibly(); return Observation.Error("Notebook execution timed out") }
        val out = p.inputStream.bufferedReader().readText().trimEnd()
        return if (p.exitValue() == 0) Observation.Success("Executed $path successfully.\n$out")
        else Observation.Error("Execution failed (exit ${p.exitValue()}):\n$out")
    }

    private fun loadNotebook(path: String): JsonObject {
        val file = File(path)
        if (!file.exists()) throw IllegalArgumentException("Notebook not found: $path")
        return json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun resolve(path: String) = path.replace("~", System.getProperty("user.home"))
}
