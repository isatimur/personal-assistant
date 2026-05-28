package com.assistant.tools.diff

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.nio.file.Files

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DiffToolTest {
    private lateinit var tmpDir: java.io.File
    private val tool = DiffTool()

    @BeforeAll fun setup() { tmpDir = Files.createTempDirectory("diff-test").toFile() }
    @AfterAll fun cleanup() { tmpDir.deleteRecursively() }

    @Test fun `diff_files shows diff between two files`() = runTest {
        val f1 = java.io.File(tmpDir, "orig.txt").also { it.writeText("line1\nline2\nline3\n") }
        val f2 = java.io.File(tmpDir, "mod.txt").also { it.writeText("line1\nline2 modified\nline3\n") }
        val result = tool.execute(ToolCall("diff_files", mapOf("file1" to f1.path, "file2" to f2.path)))
        assertTrue(result is Observation.Success)
        val text = (result as Observation.Success).result
        assertTrue(text.contains("line2"))
    }

    @Test fun `diff_files on identical files returns no diff`() = runTest {
        val f = java.io.File(tmpDir, "same.txt").also { it.writeText("abc\n") }
        val result = tool.execute(ToolCall("diff_files", mapOf("file1" to f.path, "file2" to f.path)))
        assertTrue(result is Observation.Success)
        // no diff means empty or "(no diff)"
        val text = (result as Observation.Success).result
        assertTrue(text.isBlank() || text.contains("no diff"))
    }

    @Test fun `diff_strings compares two strings`() = runTest {
        val result = tool.execute(ToolCall("diff_strings", mapOf(
            "original" to "hello\nworld\n",
            "modified" to "hello\nkotlin\n"
        )))
        assertTrue(result is Observation.Success)
        val text = (result as Observation.Success).result
        assertTrue(text.contains("world") || text.contains("kotlin"))
    }

    @Test fun `diff_apply patches a file`() = runTest {
        val file = java.io.File(tmpDir, "patch_me.txt").also { it.writeText("alpha\nbeta\ngamma\n") }
        // Generate a patch
        val modFile = java.io.File(tmpDir, "patch_me_mod.txt").also { it.writeText("alpha\nbeta modified\ngamma\n") }
        val diffResult = tool.execute(ToolCall("diff_files", mapOf(
            "file1" to file.path,
            "file2" to modFile.path
        ))) as Observation.Success
        val patch = diffResult.result

        val applyResult = tool.execute(ToolCall("diff_apply", mapOf("file" to file.path, "patch" to patch)))
        assertTrue(applyResult is Observation.Success)
        assertTrue(file.readText().contains("beta modified"))
    }

    @Test fun `diff_files on missing file returns error`() = runTest {
        val result = tool.execute(ToolCall("diff_files", mapOf(
            "file1" to "/tmp/no_such_file_abc.txt",
            "file2" to "/tmp/no_such_file_xyz.txt"
        )))
        assertTrue(result is Observation.Error)
    }

    @Test fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("diff_unknown", emptyMap())) is Observation.Error)
    }
}
