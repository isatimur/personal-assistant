package com.assistant.tools.filesystem

import com.assistant.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.nio.file.Files

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FileSystemToolTest {
    private lateinit var tmpDir: java.nio.file.Path
    private lateinit var tool: FileSystemTool

    @BeforeAll fun setup() {
        tmpDir = Files.createTempDirectory("assistant-test")
        tool = FileSystemTool(allowedPaths = listOf(tmpDir.toString()))
    }
    @AfterAll fun cleanup() { tmpDir.toFile().deleteRecursively() }

    @Test
    fun `write then read file`() = runTest {
        val path = "$tmpDir/hello.txt"
        val writeResult = tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "hello world")))
        assertTrue(writeResult is Observation.Success)
        val readResult = tool.execute(ToolCall("file_read", mapOf("path" to path)))
        assertEquals("hello world", (readResult as Observation.Success).result)
    }

    @Test
    fun `list directory`() = runTest {
        tmpDir.resolve("a.txt").toFile().writeText("a")
        tmpDir.resolve("b.txt").toFile().writeText("b")
        val result = tool.execute(ToolCall("file_list", mapOf("path" to tmpDir.toString()))) as Observation.Success
        assertTrue(result.result.contains("a.txt"))
        assertTrue(result.result.contains("b.txt"))
    }

    @Test
    fun `read non-existent file returns error`() = runTest {
        val result = tool.execute(ToolCall("file_read", mapOf("path" to "/tmp/does_not_exist_xyz.txt")))
        assertTrue(result is Observation.Error)
    }

    @Test
    fun `unknown command returns error`() = runTest {
        assertTrue(tool.execute(ToolCall("file_unknown", mapOf())) is Observation.Error)
    }

    // ── sandboxing ────────────────────────────────────────────────────────────

    @Test
    fun `read outside allowed root returns access denied error`() = runTest {
        val result = tool.execute(ToolCall("file_read", mapOf("path" to "/etc/passwd")))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("Permission denied"))
    }

    @Test
    fun `write outside allowed root returns access denied error`() = runTest {
        val result = tool.execute(ToolCall("file_write", mapOf("path" to "/tmp/evil.txt", "content" to "bad")))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("Permission denied"))
    }

    @Test
    fun `list outside allowed root returns access denied error`() = runTest {
        val result = tool.execute(ToolCall("file_list", mapOf("path" to "/etc")))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("Permission denied"))
    }

    // ── oversized file ────────────────────────────────────────────────────────

    @Test
    fun `reading file over 100 KB returns truncated content with notice`() = runTest {
        val bigFile = tmpDir.resolve("big.txt").toFile()
        bigFile.writeBytes(ByteArray(110 * 1024) { 'X'.code.toByte() })
        val result = tool.execute(ToolCall("file_read", mapOf("path" to bigFile.absolutePath)))
        assertTrue(result is Observation.Success)
        val text = (result as Observation.Success).result
        assertTrue(text.contains("truncated"), "Expected truncation notice in: $text")
    }

    // ── file_read_range ───────────────────────────────────────────────────────

    @Test
    fun `file_read_range returns specific lines`() = runTest {
        val path = "$tmpDir/lines.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "line1\nline2\nline3\nline4\nline5")))
        val result = tool.execute(ToolCall("file_read_range", mapOf("path" to path, "start_line" to "2", "end_line" to "4"))) as Observation.Success
        assertTrue(result.result.contains("line2"))
        assertTrue(result.result.contains("line4"))
        assertFalse(result.result.contains("line1"))
        assertFalse(result.result.contains("line5"))
    }

    // ── file_edit ─────────────────────────────────────────────────────────────

    @Test
    fun `file_edit replaces unique string`() = runTest {
        val path = "$tmpDir/edit.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "hello world")))
        val result = tool.execute(ToolCall("file_edit", mapOf("path" to path, "old_string" to "world", "new_string" to "Kotlin")))
        assertTrue(result is Observation.Success)
        val content = (tool.execute(ToolCall("file_read", mapOf("path" to path))) as Observation.Success).result
        assertEquals("hello Kotlin", content)
    }

    @Test
    fun `file_edit returns error when old_string not found`() = runTest {
        val path = "$tmpDir/edit2.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "abc")))
        assertTrue(tool.execute(ToolCall("file_edit", mapOf("path" to path, "old_string" to "xyz", "new_string" to "abc"))) is Observation.Error)
    }

    @Test
    fun `file_edit returns error when old_string is not unique`() = runTest {
        val path = "$tmpDir/dup.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "foo foo foo")))
        val result = tool.execute(ToolCall("file_edit", mapOf("path" to path, "old_string" to "foo", "new_string" to "bar")))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("3 times"))
    }

    // ── file_grep ─────────────────────────────────────────────────────────────

    @Test
    fun `file_grep finds matching lines`() = runTest {
        val file = tmpDir.resolve("search.txt").toFile()
        file.writeText("apple\nbanana\nAppLE\norange")
        val result = tool.execute(ToolCall("file_grep", mapOf(
            "pattern" to "apple",
            "path" to tmpDir.toString(),
            "glob" to "search.txt"
        ))) as Observation.Success
        assertTrue(result.result.contains("apple"))
        assertFalse(result.result.contains("banana"))
    }

    @Test
    fun `file_grep is case insensitive when requested`() = runTest {
        val file = tmpDir.resolve("ci.txt").toFile()
        file.writeText("Apple\nBANANA\napple")
        val result = tool.execute(ToolCall("file_grep", mapOf(
            "pattern" to "apple",
            "path" to tmpDir.toString(),
            "glob" to "ci.txt",
            "ignore_case" to "true"
        ))) as Observation.Success
        assertTrue(result.result.contains("Apple"))
        assertTrue(result.result.contains("apple"))
    }

    @Test
    fun `file_grep returns no matches message`() = runTest {
        val result = tool.execute(ToolCall("file_grep", mapOf(
            "pattern" to "xyznotexist",
            "path" to tmpDir.toString()
        ))) as Observation.Success
        assertTrue(result.result.contains("No matches"))
    }

    // ── file_glob ─────────────────────────────────────────────────────────────

    @Test
    fun `file_glob finds files by pattern`() = runTest {
        tmpDir.resolve("glob_match.kt").toFile().writeText("content")
        tmpDir.resolve("glob_skip.log").toFile().writeText("content")
        val result = tool.execute(ToolCall("file_glob", mapOf(
            "pattern" to "*.kt",
            "base" to tmpDir.toString()
        ))) as Observation.Success
        assertTrue(result.result.contains("glob_match.kt"))
        assertFalse(result.result.contains("glob_skip.log"))
    }

    // ── file_move / file_copy ────────────────────────────────────────────────

    @Test
    fun `file_move renames a file`() = runTest {
        val src = "$tmpDir/moveMe.txt"
        val dst = "$tmpDir/moved.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to src, "content" to "movable")))
        tool.execute(ToolCall("file_move", mapOf("source" to src, "destination" to dst)))
        assertFalse(java.io.File(src).exists())
        assertTrue(java.io.File(dst).exists())
    }

    @Test
    fun `file_copy duplicates a file`() = runTest {
        val src = "$tmpDir/copyMe.txt"
        val dst = "$tmpDir/copied.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to src, "content" to "copyable")))
        tool.execute(ToolCall("file_copy", mapOf("source" to src, "destination" to dst)))
        assertTrue(java.io.File(src).exists())
        assertTrue(java.io.File(dst).exists())
    }

    // ── file_info ─────────────────────────────────────────────────────────────

    @Test
    fun `file_info returns metadata`() = runTest {
        val path = "$tmpDir/info.txt"
        tool.execute(ToolCall("file_write", mapOf("path" to path, "content" to "data")))
        val result = tool.execute(ToolCall("file_info", mapOf("path" to path))) as Observation.Success
        assertTrue(result.result.contains("bytes"))
        assertTrue(result.result.contains("Modified"))
    }

    // ── recursive file_list ──────────────────────────────────────────────────

    @Test
    fun `file_list recursive walks subdirectories`() = runTest {
        val sub = tmpDir.resolve("sub").toFile().also { it.mkdirs() }
        java.io.File(sub, "deep.txt").writeText("deep")
        val result = tool.execute(ToolCall("file_list", mapOf("path" to tmpDir.toString(), "recursive" to "true"))) as Observation.Success
        assertTrue(result.result.contains("deep.txt"))
    }
}
