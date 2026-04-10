package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.ports.MemoryType
import com.assistant.ports.TypedMemory
import com.assistant.ports.TypedMemoryPort
import com.assistant.workspace.WorkspaceLoader
import io.mockk.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.system.measureTimeMillis

class ContextAssemblerTest {
    private val memory = mockk<MemoryPort>()
    private val registry = mockk<ToolRegistry>()

    private fun emptyMemory() {
        coEvery { memory.history(any(), any()) } returns emptyList()
        coEvery { memory.facts(any()) } returns emptyList()
        coEvery { memory.search(any(), any(), any()) } returns emptyList()
    }

    @Test
    fun `system message is first`() = runTest {
        emptyMemory()
        every { registry.describe() } returns "Tool: file_system\nFile ops"

        val assembler = ContextAssembler(memory, registry, 10)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "hello", Channel.TELEGRAM))
        assertEquals("system", messages.first().role)
        assertTrue(messages.last().content.contains("hello"))
    }

    @Test
    fun `history and facts are included`() = runTest {
        coEvery { memory.history(any(), any()) } returns listOf(Message("user1", "previous", Channel.TELEGRAM))
        coEvery { memory.facts(any()) } returns listOf("User likes brevity")
        coEvery { memory.search(any(), any(), any()) } returns emptyList()
        every { registry.describe() } returns ""

        val assembler = ContextAssembler(memory, registry, 10)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "new", Channel.TELEGRAM))
        val contents = messages.map { it.content }
        assertTrue(contents.any { it.contains("previous") })
        assertTrue(contents.any { it.contains("User likes brevity") })
    }

    @Test
    fun `relevant chunks from search are included in system prompt`() = runTest {
        emptyMemory()
        coEvery { memory.search(any(), any(), any()) } returns listOf("We discussed Kotlin last week")
        every { registry.describe() } returns ""

        val assembler = ContextAssembler(memory, registry, 10, searchLimit = 5)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "remind me", Channel.TELEGRAM))
        val system = messages.first().content
        assertTrue(system.contains("Relevant past context"))
        assertTrue(system.contains("We discussed Kotlin last week"))
    }

    @Test
    fun `build runs facts, history, search, and workspace concurrently`() = runTest {
        // Each call delays 100 ms; sequential would take ~300+ ms, parallel ~100 ms
        coEvery { memory.facts(any()) }           coAnswers { delay(100); emptyList() }
        coEvery { memory.history(any(), any()) }  coAnswers { delay(100); emptyList() }
        coEvery { memory.search(any(), any(), any()) } coAnswers { delay(100); emptyList() }
        every { registry.describe() } returns ""

        val elapsed = measureTimeMillis {
            ContextAssembler(memory, registry, 10)
                .build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "hi", Channel.TELEGRAM))
        }
        // Allow generous headroom but must be well under 3 × 100 ms
        assertTrue(elapsed < 250, "Expected parallel execution (<250 ms), got ${elapsed} ms")
    }

    @Test
    fun `identity line injected when IDENTITY present`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        File(tmpDir, "IDENTITY.md").writeText("---\nname: Aria\nemoji: 🤖\nvibe: direct\n---\n")

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hi", Channel.TELEGRAM)
        ).first().content

        assertTrue(system.contains("Aria"), "Identity name should be in system prompt")
        assertTrue(system.contains("🤖"), "Identity emoji should be in system prompt")
        assertTrue(system.contains("direct"), "Identity vibe should be in system prompt")
    }

    @Test
    fun `skills appear in system prompt`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "github.md").writeText(
            "---\nname: github\nenabled: true\ndescription: GitHub\n---\nUse gh CLI for GitHub operations."
        )

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hi", Channel.TELEGRAM)
        ).first().content

        assertTrue(system.contains("github"), "Skill name should appear in system prompt")
        assertTrue(system.contains("Use gh CLI for GitHub operations."), "Skill body should appear")
    }

    @Test
    fun `bootstrap appears before soul in system prompt`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        File(tmpDir, "Soul.md").writeText("Soul content here")
        val bootstrapDir = File(tmpDir, "bootstrap").also { it.mkdirs() }
        File(bootstrapDir, "00-context.md").writeText("Bootstrap content here")

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hi", Channel.TELEGRAM)
        ).first().content

        val idxBootstrap = system.indexOf("Bootstrap content here")
        val idxSoul = system.indexOf("Soul content here")
        assertTrue(idxBootstrap < idxSoul, "Bootstrap should appear before Soul in system prompt")
    }

    @Test
    fun `USER_md content appears in system prompt after soul`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        File(tmpDir, "Soul.md").writeText("Soul content here")
        File(tmpDir, "USER.md").writeText("name: Timur\ntimezone: Europe/Bratislava")

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hi", Channel.TELEGRAM)
        ).first().content

        assertTrue(system.contains("About you:"), "System prompt should contain 'About you:' section")
        assertTrue(system.contains("name: Timur"), "System prompt should contain user data")
        val idxSoul = system.indexOf("Soul content here")
        val idxUser = system.indexOf("About you:")
        assertTrue(idxSoul < idxUser, "Soul should appear before user context")
    }

    @Test
    fun `matched agent profile appears in system prompt`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val agentsDir = File(tmpDir, "agents").also { it.mkdirs() }
        File(agentsDir, "researcher.md").writeText(
            "---\nname: Researcher\ndescription: Deep research\ntriggers: research, look up\nenabled: true\n---\nYou are an expert researcher."
        )

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "research Kotlin coroutines", Channel.TELEGRAM)
        ).first().content

        assertTrue(system.contains("Active Agent: Researcher"), "Active agent header should appear")
        assertTrue(system.contains("You are an expert researcher."), "Agent extension should appear")
    }

    @Test
    fun `no agent profile injected when no trigger matches`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val agentsDir = File(tmpDir, "agents").also { it.mkdirs() }
        File(agentsDir, "researcher.md").writeText(
            "---\nname: Researcher\ntriggers: research\nenabled: true\n---\nResearcher extension."
        )

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hello world", Channel.TELEGRAM)
        ).first().content

        assertFalse(system.contains("Active Agent:"), "No profile should be injected for non-matching message")
    }

    @Test
    fun `imageUrl from Message is propagated to last ChatMessage`() = runTest {
        emptyMemory()
        every { registry.describe() } returns ""

        val assembler = ContextAssembler(memory, registry, 10)
        val imageUrl = "https://api.telegram.org/file/bot123/photos/photo.jpg"
        val messages = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "describe this image", Channel.TELEGRAM, imageUrl = imageUrl)
        )

        val lastMsg = messages.last()
        assertEquals("user", lastMsg.role)
        assertEquals("describe this image", lastMsg.content)
        assertEquals(imageUrl, lastMsg.imageUrl)
    }

    @Test
    fun `imageUrl is null when not provided in Message`() = runTest {
        emptyMemory()
        every { registry.describe() } returns ""

        val assembler = ContextAssembler(memory, registry, 10)
        val messages = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hello", Channel.TELEGRAM)
        )

        assertNull(messages.last().imageUrl)
    }

    @Test
    fun `typed memory index and auto-loaded files appear in system prompt`() = runTest {
        emptyMemory()
        every { registry.describe() } returns ""

        val typedPort = mockk<TypedMemoryPort>()
        val indexEntry = TypedMemory("user_profile.md", "User Profile", "user goals and timezone", MemoryType.USER, "- timezone: UTC+3\n- goal: ship faster")
        coEvery { typedPort.index() } returns listOf(indexEntry)
        coEvery { typedPort.autoLoad() } returns listOf(indexEntry)

        val assembler = ContextAssembler(memory, registry, 10, typedMemoryPort = typedPort)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "hi", Channel.TELEGRAM))

        val system = messages.first { it.role == "system" }.content
        assertTrue(system.contains("Memory Index"), "Expected index section in prompt")
        assertTrue(system.contains("user_profile.md"), "Expected filename in index")
        assertTrue(system.contains("timezone: UTC+3"), "Expected auto-loaded body in prompt")
    }

    @Test
    fun `typed memory section is absent when index is empty`() = runTest {
        emptyMemory()
        every { registry.describe() } returns ""

        val typedPort = mockk<TypedMemoryPort>()
        coEvery { typedPort.index() } returns emptyList()
        coEvery { typedPort.autoLoad() } returns emptyList()

        val assembler = ContextAssembler(memory, registry, 10, typedMemoryPort = typedPort)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "hi", Channel.TELEGRAM))

        val system = messages.first { it.role == "system" }.content
        assertFalse(system.contains("Memory Index"), "Index section should be absent when empty")
    }

    @Test
    fun `auto-loaded memories appear even when typed index is empty`() = runTest {
        emptyMemory()
        every { registry.describe() } returns ""

        val typedPort = mockk<TypedMemoryPort>()
        val autoEntry = TypedMemory("feedback_style.md", "Feedback Style", "response preferences", MemoryType.FEEDBACK, "- prefer bullet points")
        coEvery { typedPort.index() } returns emptyList()
        coEvery { typedPort.autoLoad() } returns listOf(autoEntry)

        val assembler = ContextAssembler(memory, registry, 10, typedMemoryPort = typedPort)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "hi", Channel.TELEGRAM))

        val system = messages.first { it.role == "system" }.content
        assertFalse(system.contains("Memory Index"), "Index section should be absent when index is empty")
        assertTrue(system.contains("Always-loaded memories"), "Auto-loaded section should be present")
        assertTrue(system.contains("prefer bullet points"), "Auto-loaded body should appear in prompt")
    }
}
