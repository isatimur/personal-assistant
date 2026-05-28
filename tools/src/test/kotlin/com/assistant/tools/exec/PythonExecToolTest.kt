package com.assistant.tools.exec

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PythonExecToolTest {
    private lateinit var tool: PythonExecTool

    @BeforeAll fun checkPython() {
        val p = ProcessBuilder("python3", "--version").redirectErrorStream(true).start()
        p.waitFor()
        assumeTrue(p.exitValue() == 0, "python3 not available — skipping PythonExecTool tests")
    }

    @BeforeEach fun setup() { tool = PythonExecTool(defaultTimeoutMs = 15_000) }
    @AfterEach fun teardown() { tool.close() }

    @Test fun `simple print`() = runTest {
        val result = tool.execute(ToolCall("python_exec", mapOf("code" to "print('hello_py')"))) as Observation.Success
        assertTrue(result.result.contains("hello_py"))
    }

    @Test fun `arithmetic expression`() = runTest {
        val result = tool.execute(ToolCall("python_exec", mapOf("code" to "print(2 + 2)"))) as Observation.Success
        assertTrue(result.result.contains("4"))
    }

    @Test fun `session state persists across calls`() = runTest {
        tool.execute(ToolCall("python_exec", mapOf("code" to "x = 42")))
        val result = tool.execute(ToolCall("python_exec", mapOf("code" to "print(x)"))) as Observation.Success
        assertTrue(result.result.contains("42"))
    }

    @Test fun `reset clears session state`() = runTest {
        tool.execute(ToolCall("python_exec", mapOf("code" to "y = 99")))
        tool.execute(ToolCall("python_reset", emptyMap()))
        val result = tool.execute(ToolCall("python_exec", mapOf("code" to "print(y)")))
        // After reset 'y' is gone — should be an error or contain NameError
        val text = (result as Observation.Success).result
        assertTrue(text.contains("NameError") || text.contains("not defined"))
    }

    @Test fun `multi-line code`() = runTest {
        val code = "def greet(n):\n    return f'Hi {n}'\nprint(greet('World'))"
        val result = tool.execute(ToolCall("python_exec", mapOf("code" to code))) as Observation.Success
        assertTrue(result.result.contains("Hi World"))
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("python_unknown", emptyMap())) is Observation.Error)
    }
}
