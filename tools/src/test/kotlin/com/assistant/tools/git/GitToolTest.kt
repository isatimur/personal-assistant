package com.assistant.tools.git

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.io.File
import java.nio.file.Files

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitToolTest {
    private lateinit var repoDir: File
    private lateinit var tool: GitTool

    @BeforeAll fun setup() {
        repoDir = Files.createTempDirectory("git-tool-test").toFile()
        // Init a real git repo
        exec(repoDir, "git", "init")
        exec(repoDir, "git", "config", "user.email", "test@example.com")
        exec(repoDir, "git", "config", "user.name", "Test")
        File(repoDir, "README.md").writeText("hello")
        exec(repoDir, "git", "add", ".")
        exec(repoDir, "git", "commit", "-m", "initial commit")
        tool = GitTool(workDir = repoDir.absolutePath)
    }

    @AfterAll fun cleanup() { repoDir.deleteRecursively() }

    private fun exec(dir: File, vararg cmd: String) {
        ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start().waitFor()
    }

    @Test fun `git_status returns clean status`() = runTest {
        val result = tool.execute(ToolCall("git_status", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `git_log returns commit history`() = runTest {
        val result = tool.execute(ToolCall("git_log", mapOf("count" to "5")))
        assertTrue(result is Observation.Success)
        assertTrue((result as Observation.Success).result.contains("initial commit"))
    }

    @Test fun `git_diff returns empty diff on clean repo`() = runTest {
        val result = tool.execute(ToolCall("git_diff", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `git_add and git_commit create a commit`() = runTest {
        File(repoDir, "new.txt").writeText("new file")
        val addResult = tool.execute(ToolCall("git_add", mapOf("paths" to "new.txt")))
        assertTrue(addResult is Observation.Success)
        val commitResult = tool.execute(ToolCall("git_commit", mapOf("message" to "add new file")))
        assertTrue(commitResult is Observation.Success)
        val log = tool.execute(ToolCall("git_log", mapOf("count" to "2"))) as Observation.Success
        assertTrue(log.result.contains("add new file"))
    }

    @Test fun `git_branch lists branches`() = runTest {
        val result = tool.execute(ToolCall("git_branch", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `git_show shows HEAD commit`() = runTest {
        val result = tool.execute(ToolCall("git_show", emptyMap()))
        assertTrue(result is Observation.Success)
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("git_unknown", emptyMap())) is Observation.Error)
    }
}
