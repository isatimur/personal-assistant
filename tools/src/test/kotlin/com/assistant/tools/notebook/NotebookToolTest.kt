package com.assistant.tools.notebook

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.io.File
import java.nio.file.Files

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotebookToolTest {
    private lateinit var tmpDir: File
    private val tool = NotebookTool()
    private val json = Json { prettyPrint = true }

    @BeforeAll fun setup() { tmpDir = Files.createTempDirectory("nb-test").toFile() }
    @AfterAll fun cleanup() { tmpDir.deleteRecursively() }

    private fun createNotebook(cells: List<Pair<String, String>>): File {
        val cellArray = JsonArray(cells.map { (type, src) ->
            buildJsonObject {
                put("cell_type", type)
                put("metadata", JsonObject(emptyMap()))
                put("source", JsonArray(src.lines().mapIndexed { i, l ->
                    JsonPrimitive(if (i < src.lines().size - 1) "$l\n" else l)
                }))
                if (type == "code") {
                    put("outputs", JsonArray(emptyList()))
                    put("execution_count", JsonNull)
                }
            }
        })
        val nb = buildJsonObject {
            put("nbformat", 4)
            put("nbformat_minor", 5)
            put("metadata", buildJsonObject {
                put("kernelspec", buildJsonObject {
                    put("display_name", "Python 3")
                    put("language", "python")
                    put("name", "python3")
                })
            })
            put("cells", cellArray)
        }
        val f = File(tmpDir, "test_${System.nanoTime()}.ipynb")
        f.writeText(json.encodeToString(JsonObject.serializer(), nb))
        return f
    }

    @Test fun `read notebook shows cells`() = runTest {
        val nb = createNotebook(listOf("code" to "x = 1", "markdown" to "# Title"))
        val result = tool.execute(ToolCall("notebook_read", mapOf("path" to nb.path))) as Observation.Success
        assertTrue(result.result.contains("x = 1"))
        assertTrue(result.result.contains("Title"))
    }

    @Test fun `add_cell appends a new cell`() = runTest {
        val nb = createNotebook(listOf("code" to "a = 1"))
        tool.execute(ToolCall("notebook_add_cell", mapOf(
            "path" to nb.path,
            "cell_type" to "code",
            "source" to "b = 2"
        )))
        val result = tool.execute(ToolCall("notebook_read", mapOf("path" to nb.path))) as Observation.Success
        assertTrue(result.result.contains("b = 2"))
    }

    @Test fun `edit_cell replaces source`() = runTest {
        val nb = createNotebook(listOf("code" to "old = 1"))
        tool.execute(ToolCall("notebook_edit_cell", mapOf("path" to nb.path, "index" to "0", "source" to "new = 99")))
        val result = tool.execute(ToolCall("notebook_read", mapOf("path" to nb.path))) as Observation.Success
        assertTrue(result.result.contains("new = 99"))
        assertFalse(result.result.contains("old = 1"))
    }

    @Test fun `delete_cell removes it`() = runTest {
        val nb = createNotebook(listOf("code" to "keep = 1", "code" to "remove = 2"))
        tool.execute(ToolCall("notebook_delete_cell", mapOf("path" to nb.path, "index" to "1")))
        val result = tool.execute(ToolCall("notebook_read", mapOf("path" to nb.path))) as Observation.Success
        assertFalse(result.result.contains("remove = 2"))
        assertTrue(result.result.contains("keep = 1"))
    }

    @Test fun `edit_cell out of bounds returns error`() = runTest {
        val nb = createNotebook(listOf("code" to "x = 1"))
        assertTrue(tool.execute(ToolCall("notebook_edit_cell", mapOf(
            "path" to nb.path, "index" to "99", "source" to "x = 2"
        ))) is Observation.Error)
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("notebook_unknown", emptyMap())) is Observation.Error)
    }
}
