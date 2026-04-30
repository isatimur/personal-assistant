package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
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
    fun `relevant chunks from search are included in messages`() = runTest {
        emptyMemory()
        coEvery { memory.search(any(), any(), any()) } returns listOf("We discussed Kotlin last week")
        every { registry.describe() } returns ""

        val assembler = ContextAssembler(memory, registry, 10, searchLimit = 5)
        val messages = assembler.build(Session("s1", "user1", Channel.TELEGRAM), Message("user1", "remind me", Channel.TELEGRAM))
        val allContent = messages.joinToString("\n") { it.content }
        assertTrue(allContent.contains("Relevant past context"), "Relevant past context should appear somewhere in messages")
        assertTrue(allContent.contains("We discussed Kotlin last week"), "Search result should appear in messages")
    }

    @Test
    fun `build runs history and search concurrently`() = runTest {
        // facts is frozen in buildFrozenContext; history and search run in parallel per-message.
        // Sequential: facts(100ms) + history(100ms) + search(100ms) = ~300ms
        // Actual: facts(100ms) then [history+search in parallel](100ms) = ~200ms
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
    fun `skill name and description appear in system prompt as manifest`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "github.md").writeText(
            "---\nname: github\nenabled: true\ndescription: GitHub ops via gh CLI\n---\nUse gh CLI for GitHub operations."
        )

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val system = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hi", Channel.TELEGRAM)
        ).first().content

        assertTrue(system.contains("github"), "Skill name should appear")
        assertTrue(system.contains("GitHub ops via gh CLI"), "Skill description should appear")
        assertFalse(system.contains("Use gh CLI for GitHub operations."), "Skill body must NOT appear in manifest mode")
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
    fun `matched agent profile content appears in messages`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val agentsDir = File(tmpDir, "agents").also { it.mkdirs() }
        File(agentsDir, "researcher.md").writeText(
            "---\nname: Researcher\ndescription: Deep research\ntriggers: research, look up\nenabled: true\n---\nYou are an expert researcher."
        )

        val workspace = WorkspaceLoader(tmpDir)
        val assembler = ContextAssembler(memory, registry, 10, workspace = workspace)
        val messages = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "research Kotlin coroutines", Channel.TELEGRAM)
        )

        val allContent = messages.joinToString("\n") { it.content }
        assertTrue(allContent.contains("You are an expert researcher."), "Agent extension should appear somewhere in messages")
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
        val messages = assembler.build(
            Session("s1", "user1", Channel.TELEGRAM),
            Message("user1", "hello world", Channel.TELEGRAM)
        )

        val allContent = messages.joinToString("\n") { it.content }
        assertFalse(allContent.contains("Researcher extension."), "No profile should be injected for non-matching message")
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

    // ── frozen prompt cache ───────────────────────────────────────────────────

    @Test
    fun `workspace files loaded only once for same session`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val workspaceMock = mockk<WorkspaceLoader>(relaxed = true)
        coEvery { workspaceMock.loadBootstrap() } returns null
        coEvery { workspaceMock.loadIdentity() } returns null
        coEvery { workspaceMock.loadSoul() } returns null
        coEvery { workspaceMock.loadUser() } returns null
        coEvery { workspaceMock.loadSkillManifest() } returns emptyList()
        coEvery { workspaceMock.loadAgentProfiles() } returns emptyList()

        val assembler = ContextAssembler(memory, registry, 10, workspace = workspaceMock)
        val session = Session("s-cache", "user1", Channel.TELEGRAM)
        val msg = Message("user1", "hi", Channel.TELEGRAM)

        assembler.build(session, msg)
        assembler.build(session, msg)

        coVerify(exactly = 1) { workspaceMock.loadBootstrap() }
        coVerify(exactly = 1) { workspaceMock.loadIdentity() }
        coVerify(exactly = 1) { workspaceMock.loadSoul() }
        coVerify(exactly = 1) { workspaceMock.loadUser() }
        coVerify(exactly = 1) { workspaceMock.loadSkillManifest() }
        coVerify(exactly = 1) { workspaceMock.loadAgentProfiles() }
    }

    @Test
    fun `different sessions each trigger a workspace load`(@TempDir tmpDir: File) = runTest {
        emptyMemory()
        every { registry.describe() } returns ""
        val workspaceMock = mockk<WorkspaceLoader>(relaxed = true)
        coEvery { workspaceMock.loadBootstrap() } returns null
        coEvery { workspaceMock.loadIdentity() } returns null
        coEvery { workspaceMock.loadSoul() } returns null
        coEvery { workspaceMock.loadUser() } returns null
        coEvery { workspaceMock.loadSkillManifest() } returns emptyList()
        coEvery { workspaceMock.loadAgentProfiles() } returns emptyList()

        val assembler = ContextAssembler(memory, registry, 10, workspace = workspaceMock)
        val msg = Message("user1", "hi", Channel.TELEGRAM)

        assembler.build(Session("s-1", "user1", Channel.TELEGRAM), msg)
        assembler.build(Session("s-2", "user1", Channel.TELEGRAM), msg)

        coVerify(exactly = 2) { workspaceMock.loadSoul() }
    }

    @Test
    fun `memory search and history still called on every build`(@TempDir tmpDir: File) = runTest {
        every { registry.describe() } returns ""
        val workspaceMock = mockk<WorkspaceLoader>(relaxed = true)
        coEvery { workspaceMock.loadBootstrap() } returns null
        coEvery { workspaceMock.loadIdentity() } returns null
        coEvery { workspaceMock.loadSoul() } returns null
        coEvery { workspaceMock.loadUser() } returns null
        coEvery { workspaceMock.loadSkillManifest() } returns emptyList()
        coEvery { workspaceMock.loadAgentProfiles() } returns emptyList()
        coEvery { memory.facts(any()) } returns emptyList()
        coEvery { memory.history(any(), any()) } returns emptyList()
        coEvery { memory.search(any(), any(), any()) } returns emptyList()

        val assembler = ContextAssembler(memory, registry, 10, workspace = workspaceMock)
        val session = Session("s-cache2", "user1", Channel.TELEGRAM)
        val msg = Message("user1", "hi", Channel.TELEGRAM)

        assembler.build(session, msg)
        assembler.build(session, msg)

        coVerify(exactly = 2) { memory.history(any(), any()) }
        coVerify(exactly = 2) { memory.search(any(), any(), any()) }
        coVerify(exactly = 1) { memory.facts(any()) }
    }
}
