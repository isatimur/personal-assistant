package com.assistant.memory

import com.assistant.ports.MemoryType
import com.assistant.ports.TypedMemory
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TypedMemoryStoreTest {

    @TempDir
    lateinit var tmpDir: File

    private fun store() = TypedMemoryStore(tmpDir)

    private fun mem(filename: String = "test.md", type: MemoryType = MemoryType.USER) =
        TypedMemory(filename, "Test Name", "test description", type, "body content here")

    @Test
    fun `index returns empty list when MEMORY dot md does not exist`() = runTest {
        assertTrue(store().index().isEmpty())
    }

    @Test
    fun `create writes file with frontmatter and adds to index`() = runTest {
        val s = store()
        val m = mem()
        s.create(m)

        val file = File(tmpDir, "test.md")
        assertTrue(file.exists())
        val content = file.readText()
        assertTrue(content.contains("name: Test Name"))
        assertTrue(content.contains("type: user"))
        assertTrue(content.contains("body content here"))

        val index = File(tmpDir, "MEMORY.md").readText()
        assertTrue(index.contains("test.md"))
        assertTrue(index.contains("Test Name"))
    }

    @Test
    fun `view returns memory from file`() = runTest {
        val s = store()
        s.create(mem())
        val result = s.view("test.md")
        assertNotNull(result)
        assertEquals("Test Name", result!!.name)
        assertEquals(MemoryType.USER, result.type)
        assertEquals("body content here", result.body)
    }

    @Test
    fun `view returns null for missing file`() = runTest {
        assertNull(store().view("missing.md"))
    }

    @Test
    fun `create throws if file already exists`() = runTest {
        val s = store()
        s.create(mem())
        assertThrows<IllegalArgumentException> { s.create(mem()) }
    }

    @Test
    fun `update overwrites body and updates index`() = runTest {
        val s = store()
        s.create(mem())
        val updated = mem().copy(name = "Updated Name", description = "updated desc", body = "new body")
        s.update(updated)

        val result = s.view("test.md")!!
        assertEquals("Updated Name", result.name)
        assertEquals("new body", result.body)

        val index = File(tmpDir, "MEMORY.md").readText()
        assertTrue(index.contains("Updated Name"))
    }

    @Test
    fun `update throws if file does not exist`() = runTest {
        assertThrows<IllegalArgumentException> { store().update(mem("missing.md")) }
    }

    @Test
    fun `delete removes file and index entry`() = runTest {
        val s = store()
        s.create(mem())
        s.delete("test.md")

        assertFalse(File(tmpDir, "test.md").exists())
        val index = File(tmpDir, "MEMORY.md").readText()
        assertFalse(index.contains("test.md"))
    }

    @Test
    fun `rename moves file and updates index`() = runTest {
        val s = store()
        s.create(mem("old.md"))
        s.rename("old.md", "new.md")

        assertFalse(File(tmpDir, "old.md").exists())
        assertTrue(File(tmpDir, "new.md").exists())
        val index = File(tmpDir, "MEMORY.md").readText()
        assertFalse(index.contains("old.md"))
        assertTrue(index.contains("new.md"))
    }

    @Test
    fun `search finds files by body keyword`() = runTest {
        val s = store()
        s.create(TypedMemory("a.md", "Alpha", "desc", MemoryType.USER, "I like coffee"))
        s.create(TypedMemory("b.md", "Beta", "desc", MemoryType.FEEDBACK, "prefers bullet points"))
        val results = s.search("coffee")
        assertEquals(1, results.size)
        assertEquals("a.md", results[0].filename)
    }

    @Test
    fun `search filters by type`() = runTest {
        val s = store()
        s.create(TypedMemory("a.md", "Alpha", "desc", MemoryType.USER, "coffee"))
        s.create(TypedMemory("b.md", "Beta", "desc", MemoryType.FEEDBACK, "coffee"))
        val results = s.search("coffee", MemoryType.USER)
        assertEquals(1, results.size)
        assertEquals("a.md", results[0].filename)
    }

    @Test
    fun `autoLoad returns only USER and FEEDBACK files`() = runTest {
        val s = store()
        s.create(TypedMemory("u.md", "User", "desc", MemoryType.USER, "body"))
        s.create(TypedMemory("f.md", "Feedback", "desc", MemoryType.FEEDBACK, "body"))
        s.create(TypedMemory("p.md", "Project", "desc", MemoryType.PROJECT, "body"))
        s.create(TypedMemory("r.md", "Ref", "desc", MemoryType.REFERENCE, "body"))
        val result = s.autoLoad()
        val types = result.map { it.type }.toSet()
        assertEquals(setOf(MemoryType.USER, MemoryType.FEEDBACK), types)
        assertFalse(result.any { it.type == MemoryType.PROJECT })
    }

    @Test
    fun `index stays in sync after multiple mutations`() = runTest {
        val s = store()
        s.create(TypedMemory("a.md", "Alpha", "desc a", MemoryType.USER, "body"))
        s.create(TypedMemory("b.md", "Beta", "desc b", MemoryType.PROJECT, "body"))
        s.delete("a.md")
        val index = s.index()
        assertEquals(1, index.size)
        assertEquals("b.md", index[0].filename)
    }

    @Test
    fun `create rejects path traversal in filename`() = runTest {
        assertThrows<IllegalArgumentException> { store().create(mem("../escape.md")) }
    }

    @Test
    fun `create rejects reserved filenames`() = runTest {
        assertThrows<IllegalArgumentException> { store().create(mem("Soul.md")) }
        assertThrows<IllegalArgumentException> { store().create(mem("USER.md")) }
    }

    @Test
    fun `rename rejects collision with existing target`() = runTest {
        val s = store()
        s.create(mem("a.md"))
        s.create(TypedMemory("b.md", "B", "desc", MemoryType.USER, "body"))
        assertThrows<IllegalArgumentException> { s.rename("a.md", "b.md") }
        // original files should still exist
        assertTrue(File(tmpDir, "a.md").exists())
        assertTrue(File(tmpDir, "b.md").exists())
    }
}
