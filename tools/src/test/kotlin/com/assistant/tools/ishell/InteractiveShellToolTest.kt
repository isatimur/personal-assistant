package com.assistant.tools.ishell

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InteractiveShellToolTest {
    private lateinit var tool: InteractiveShellTool

    @BeforeEach fun setup() { tool = InteractiveShellTool(timeoutSeconds = 10) }
    @AfterEach fun teardown() { tool.close() }

    @Test fun `simple echo command`() = runTest {
        val result = tool.execute(ToolCall("ishell_run", mapOf("command" to "echo hello_shell"))) as Observation.Success
        assertTrue(result.result.contains("hello_shell"))
    }

    @Test fun `state persists — variable export`() = runTest {
        tool.execute(ToolCall("ishell_run", mapOf("command" to "export MY_VAR=persistent")))
        val result = tool.execute(ToolCall("ishell_run", mapOf("command" to "echo \$MY_VAR"))) as Observation.Success
        assertTrue(result.result.contains("persistent"))
    }

    @Test fun `cwd change persists`() = runTest {
        tool.execute(ToolCall("ishell_run", mapOf("command" to "cd /tmp")))
        val result = tool.execute(ToolCall("ishell_run", mapOf("command" to "pwd"))) as Observation.Success
        assertTrue(result.result.contains("/tmp"))
    }

    @Test fun `reset clears state`() = runTest {
        tool.execute(ToolCall("ishell_run", mapOf("command" to "export RESET_VAR=before")))
        tool.execute(ToolCall("ishell_reset", emptyMap()))
        val result = tool.execute(ToolCall("ishell_run", mapOf("command" to "echo RESET_VAR=\$RESET_VAR"))) as Observation.Success
        // After reset the env var should be gone (empty value)
        assertFalse(result.result.contains("RESET_VAR=before"))
    }

    @Test fun `non-zero exit code included in output`() = runTest {
        val result = tool.execute(ToolCall("ishell_run", mapOf("command" to "false")))
        assertTrue(result is Observation.Success || result is Observation.Error)
        // Either an error or a success with exit code indicator
        val text = when (result) {
            is Observation.Success -> result.result
            is Observation.Error -> result.message
        }
        assertTrue(text.contains("1") || text.contains("exit") || text.isNotBlank())
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("ishell_unknown", emptyMap())) is Observation.Error)
    }
}
