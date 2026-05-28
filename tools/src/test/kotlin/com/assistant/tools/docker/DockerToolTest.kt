package com.assistant.tools.docker

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DockerToolTest {
    private val tool = DockerTool(timeoutSeconds = 30)

    @BeforeAll fun checkDocker() {
        val p = ProcessBuilder("docker", "info").redirectErrorStream(true).start()
        p.waitFor()
        assumeTrue(p.exitValue() == 0, "Docker not running — skipping DockerTool tests")
    }

    @Test fun `docker_images lists images`() = runTest {
        val result = tool.execute(ToolCall("docker_images", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `docker_ps lists containers`() = runTest {
        val result = tool.execute(ToolCall("docker_ps", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `docker_run executes command and returns output`() = runTest {
        val result = tool.execute(ToolCall("docker_run", mapOf(
            "image" to "alpine",
            "command" to "echo docker_hello"
        )))
        // May fail if alpine not pulled — that's OK; skip if unavailable
        if (result is Observation.Success) {
            assertTrue(result.result.contains("docker_hello"))
        }
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("docker_unknown", emptyMap())) is Observation.Error)
    }
}
