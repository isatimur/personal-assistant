package com.assistant.tools.process

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProcessToolTest {
    private lateinit var tool: ProcessTool

    @BeforeEach fun setup() { tool = ProcessTool() }
    @AfterEach fun teardown() { tool.close() }

    @Test fun `start process and get output`() = runTest {
        val start = tool.execute(ToolCall("process_start", mapOf(
            "id" to "echo",
            "command" to "echo hello_process"
        )))
        assertTrue(start is Observation.Success)
        Thread.sleep(300)
        val out = tool.execute(ToolCall("process_get_output", mapOf("id" to "echo", "lines" to "10")))
        assertTrue(out is Observation.Success)
        assertTrue((out as Observation.Success).result.contains("hello_process"))
    }

    @Test fun `list shows running process`() = runTest {
        tool.execute(ToolCall("process_start", mapOf("id" to "sleep1", "command" to "sleep 5")))
        val list = tool.execute(ToolCall("process_list", emptyMap())) as Observation.Success
        assertTrue(list.result.contains("sleep1"))
    }

    @Test fun `kill stops process`() = runTest {
        tool.execute(ToolCall("process_start", mapOf("id" to "sleep2", "command" to "sleep 60")))
        val kill = tool.execute(ToolCall("process_kill", mapOf("id" to "sleep2")))
        assertTrue(kill is Observation.Success)
        val list = tool.execute(ToolCall("process_list", emptyMap())) as Observation.Success
        assertFalse(list.result.contains("sleep2"))
    }

    @Test fun `process_wait returns when process finishes`() = runTest {
        tool.execute(ToolCall("process_start", mapOf("id" to "quick", "command" to "echo done")))
        val wait = tool.execute(ToolCall("process_wait", mapOf("id" to "quick", "timeout_ms" to "5000")))
        assertTrue(wait is Observation.Success)
    }

    @Test fun `get_output on unknown id returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("process_get_output", mapOf("id" to "nope"))) is Observation.Error)
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("process_unknown", emptyMap())) is Observation.Error)
    }
}
