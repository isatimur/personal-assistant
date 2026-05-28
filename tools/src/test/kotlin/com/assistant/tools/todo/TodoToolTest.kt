package com.assistant.tools.todo

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.nio.file.Files

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TodoToolTest {
    private lateinit var todoFile: String
    private lateinit var tool: TodoTool

    @BeforeEach fun setup() {
        todoFile = Files.createTempFile("todos", ".json").toString()
        tool = TodoTool(todoFile)
    }

    @Test fun `read empty list`() = runTest {
        val result = tool.execute(ToolCall("todo_read", emptyMap())) as Observation.Success
        assertTrue(result.result.contains("no todos"))
    }

    @Test fun `add and read todo`() = runTest {
        tool.execute(ToolCall("todo_add", mapOf("text" to "Buy milk")))
        val result = tool.execute(ToolCall("todo_read", emptyMap())) as Observation.Success
        assertTrue(result.result.contains("Buy milk"))
        assertTrue(result.result.contains("[ ]"))
    }

    @Test fun `mark todo done`() = runTest {
        tool.execute(ToolCall("todo_add", mapOf("text" to "Task A")))
        tool.execute(ToolCall("todo_done", mapOf("id" to "1")))
        val result = tool.execute(ToolCall("todo_read", emptyMap())) as Observation.Success
        assertTrue(result.result.contains("[x]"))
    }

    @Test fun `delete todo`() = runTest {
        tool.execute(ToolCall("todo_add", mapOf("text" to "Temporary")))
        tool.execute(ToolCall("todo_delete", mapOf("id" to "1")))
        val result = tool.execute(ToolCall("todo_read", emptyMap())) as Observation.Success
        assertTrue(result.result.contains("no todos"))
    }

    @Test fun `todo_write replaces list`() = runTest {
        tool.execute(ToolCall("todo_add", mapOf("text" to "Old task")))
        tool.execute(ToolCall("todo_write", mapOf("items" to "Alpha\nBeta\nGamma")))
        val result = tool.execute(ToolCall("todo_read", emptyMap())) as Observation.Success
        assertTrue(result.result.contains("Alpha"))
        assertTrue(result.result.contains("Beta"))
        assertFalse(result.result.contains("Old task"))
    }

    @Test fun `done on missing id returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("todo_done", mapOf("id" to "99"))) is Observation.Error)
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("todo_unknown", emptyMap())) is Observation.Error)
    }
}
