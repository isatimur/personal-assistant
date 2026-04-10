package com.assistant.tools.memory

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.MemoryType
import com.assistant.ports.TypedMemory
import com.assistant.ports.TypedMemoryPort
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MemoryToolTest {

    private val port = mockk<TypedMemoryPort>()
    private val tool = MemoryTool(port)

    private fun call(name: String, vararg args: Pair<String, Any?>) =
        ToolCall(name, mapOf(*args).filterValues { it != null } as Map<String, Any>)

    private fun mem(filename: String = "test.md", type: MemoryType = MemoryType.USER) =
        TypedMemory(filename, "Test", "description", type, "body")

    @Test
    fun `memory_view returns file content`() = runTest {
        coEvery { port.view("test.md") } returns mem()
        val result = tool.execute(call("memory_view", "filename" to "test.md"))
        assertTrue(result is Observation.Success)
        assertTrue((result as Observation.Success).result.contains("Test"))
    }

    @Test
    fun `memory_view returns error for missing file`() = runTest {
        coEvery { port.view("missing.md") } returns null
        val result = tool.execute(call("memory_view", "filename" to "missing.md"))
        assertTrue(result is Observation.Error)
    }

    @Test
    fun `memory_create calls port create`() = runTest {
        coEvery { port.create(any()) } just runs
        val result = tool.execute(call(
            "memory_create",
            "filename" to "new.md",
            "name" to "New Memory",
            "description" to "desc",
            "type" to "user",
            "body" to "content"
        ))
        coVerify { port.create(match { it.filename == "new.md" && it.type == MemoryType.USER }) }
        assertTrue(result is Observation.Success)
    }

    @Test
    fun `memory_create returns error on duplicate file`() = runTest {
        coEvery { port.create(any()) } throws IllegalArgumentException("File already exists: new.md. Use memory_update to modify it.")
        val result = tool.execute(call(
            "memory_create",
            "filename" to "new.md",
            "name" to "New",
            "description" to "d",
            "type" to "user",
            "body" to "b"
        ))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("already exists"))
    }

    @Test
    fun `memory_update calls port update`() = runTest {
        coEvery { port.view("test.md") } returns mem()
        coEvery { port.update(any()) } just runs
        val result = tool.execute(call(
            "memory_update",
            "filename" to "test.md",
            "body" to "new body"
        ))
        coVerify { port.update(match { it.filename == "test.md" && it.body == "new body" }) }
        assertTrue(result is Observation.Success)
    }

    @Test
    fun `memory_update returns error for missing file`() = runTest {
        coEvery { port.view("missing.md") } returns null
        val result = tool.execute(call("memory_update", "filename" to "missing.md", "body" to "x"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("not found"))
    }

    @Test
    fun `memory_delete calls port delete`() = runTest {
        coEvery { port.delete("test.md") } just runs
        val result = tool.execute(call("memory_delete", "filename" to "test.md"))
        coVerify { port.delete("test.md") }
        assertTrue(result is Observation.Success)
    }

    @Test
    fun `memory_rename calls port rename`() = runTest {
        coEvery { port.rename("old.md", "new.md") } just runs
        val result = tool.execute(call("memory_rename", "from" to "old.md", "to" to "new.md"))
        coVerify { port.rename("old.md", "new.md") }
        assertTrue(result is Observation.Success)
    }

    @Test
    fun `memory_search returns results`() = runTest {
        coEvery { port.search("coffee", null) } returns listOf(mem())
        val result = tool.execute(call("memory_search", "query" to "coffee"))
        assertTrue(result is Observation.Success)
        assertTrue((result as Observation.Success).result.contains("Test"))
    }

    @Test
    fun `memory_search filters by type when provided`() = runTest {
        coEvery { port.search("x", MemoryType.FEEDBACK) } returns emptyList()
        val result = tool.execute(call("memory_search", "query" to "x", "type" to "feedback"))
        coVerify { port.search("x", MemoryType.FEEDBACK) }
        assertTrue(result is Observation.Success)
    }

    @Test
    fun `unknown command returns error`() = runTest {
        val result = tool.execute(call("memory_unknown"))
        assertTrue(result is Observation.Error)
    }

    @Test
    fun `memory_delete returns error for missing file`() = runTest {
        coEvery { port.delete("missing.md") } throws IllegalArgumentException("File not found: missing.md")
        val result = tool.execute(call("memory_delete", "filename" to "missing.md"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("not found"))
    }

    @Test
    fun `memory_rename returns error for missing source file`() = runTest {
        coEvery { port.rename("missing.md", "new.md") } throws IllegalArgumentException("File not found: missing.md")
        val result = tool.execute(call("memory_rename", "from" to "missing.md", "to" to "new.md"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("not found"))
    }

    @Test
    fun `memory_search returns error for invalid type`() = runTest {
        val result = tool.execute(call("memory_search", "query" to "coffee", "type" to "bogus"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("Invalid type"))
    }

    @Test
    fun `commands returns six command specs`() {
        assertEquals(6, tool.commands().size)
        val names = tool.commands().map { it.name }
        assertTrue(names.containsAll(listOf(
            "memory_view", "memory_create", "memory_update",
            "memory_delete", "memory_rename", "memory_search"
        )))
    }
}
