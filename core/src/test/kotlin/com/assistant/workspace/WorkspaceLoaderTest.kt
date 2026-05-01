package com.assistant.workspace

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class WorkspaceLoaderTest {

    @TempDir
    lateinit var tmpDir: File

    @Test
    fun `missing Soul returns null`() = runTest {
        assertNull(WorkspaceLoader(tmpDir).loadSoul())
    }

    @Test
    fun `valid Soul md is loaded`() = runTest {
        File(tmpDir, "Soul.md").writeText("Be helpful and concise.")
        assertEquals("Be helpful and concise.", WorkspaceLoader(tmpDir).loadSoul())
    }

    @Test
    fun `missing IDENTITY returns null`() = runTest {
        assertNull(WorkspaceLoader(tmpDir).loadIdentity())
    }

    @Test
    fun `IDENTITY frontmatter parsed correctly`() = runTest {
        File(tmpDir, "IDENTITY.md").writeText("---\nname: Aria\nemoji: 🤖\nvibe: concise, direct\n---\n")
        val identity = WorkspaceLoader(tmpDir).loadIdentity()
        assertNotNull(identity)
        assertEquals("Aria", identity!!.name)
        assertEquals("🤖", identity.emoji)
        assertEquals("concise, direct", identity.vibe)
    }

    @Test
    fun `IDENTITY without name returns null`() = runTest {
        File(tmpDir, "IDENTITY.md").writeText("---\nemoji: 🤖\nvibe: concise\n---\n")
        assertNull(WorkspaceLoader(tmpDir).loadIdentity())
    }

    @Test
    fun `missing bootstrap dir returns null`() = runTest {
        assertNull(WorkspaceLoader(tmpDir).loadBootstrap())
    }

    @Test
    fun `bootstrap files concatenated in filename order`() = runTest {
        val bootstrapDir = File(tmpDir, "bootstrap").also { it.mkdirs() }
        File(bootstrapDir, "01-second.md").writeText("Second")
        File(bootstrapDir, "00-first.md").writeText("First")
        val result = WorkspaceLoader(tmpDir).loadBootstrap()
        assertNotNull(result)
        val idxFirst = result!!.indexOf("First")
        val idxSecond = result.indexOf("Second")
        assertTrue(idxFirst < idxSecond, "00-first.md should appear before 01-second.md")
    }

    @Test
    fun `empty bootstrap dir returns null`() = runTest {
        File(tmpDir, "bootstrap").mkdirs()
        assertNull(WorkspaceLoader(tmpDir).loadBootstrap())
    }

    @Test
    fun `missing skills dir returns empty list`() = runTest {
        assertTrue(WorkspaceLoader(tmpDir).loadSkills().isEmpty())
    }

    @Test
    fun `skills filtered by enabled false`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "github.md").writeText(
            "---\nname: github\nenabled: true\ndescription: GitHub\n---\nUse gh CLI"
        )
        File(skillsDir, "disabled.md").writeText(
            "---\nname: disabled\nenabled: false\ndescription: Disabled\n---\nDisabled skill"
        )
        val skills = WorkspaceLoader(tmpDir).loadSkills()
        assertEquals(1, skills.size)
        assertEquals("github", skills[0].name)
        assertEquals("Use gh CLI", skills[0].body)
    }

    @Test
    fun `skill without enabled field is included by default`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "nofield.md").writeText(
            "---\nname: nofield\ndescription: No enabled field\n---\nSkill body"
        )
        val skills = WorkspaceLoader(tmpDir).loadSkills()
        assertEquals(1, skills.size)
        assertEquals("nofield", skills[0].name)
    }

    @Test
    fun `loadUser returns null when USER_md absent`() = runTest {
        assertNull(WorkspaceLoader(tmpDir).loadUser())
    }

    @Test
    fun `loadUser returns trimmed content when USER_md present`() = runTest {
        File(tmpDir, "USER.md").writeText("name: Timur\ntimezone: Europe/Bratislava\n")
        val result = WorkspaceLoader(tmpDir).loadUser()
        assertNotNull(result)
        assertEquals("name: Timur\ntimezone: Europe/Bratislava", result)
    }

    @Test
    fun `lastChatId returns null when file absent`() {
        assertNull(WorkspaceLoader(tmpDir).lastChatId())
    }

    @Test
    fun `lastChatId reads value from file`() {
        File(tmpDir, "last-chat-id").writeText("987654321")
        assertEquals(987654321L, WorkspaceLoader(tmpDir).lastChatId())
    }

    // ── setUserField ──────────────────────────────────────────────────────────

    @Test
    fun `setUserField updates existing key`() = runTest {
        val userFile = File(tmpDir, "USER.md").also { it.writeText("name: Timur\ntimezone: Europe/Bratislava\n") }
        WorkspaceLoader(tmpDir).setUserField("timezone", "Europe/London")
        val lines = userFile.readText().lines().filter { it.isNotBlank() }
        assertTrue(lines.any { it == "timezone: Europe/London" })
        assertFalse(lines.any { it.contains("Bratislava") })
    }

    @Test
    fun `setUserField appends new key`() = runTest {
        val userFile = File(tmpDir, "USER.md").also { it.writeText("name: Timur\n") }
        WorkspaceLoader(tmpDir).setUserField("goals", "ship product")
        val text = userFile.readText()
        assertTrue(text.contains("goals: ship product"))
    }

    @Test
    fun `setUserField creates USER_md when absent`() = runTest {
        val userFile = File(tmpDir, "USER.md")
        assertFalse(userFile.exists())
        WorkspaceLoader(tmpDir).setUserField("name", "Alice")
        assertTrue(userFile.exists())
        assertTrue(userFile.readText().contains("name: Alice"))
    }

    // ── loadAgentProfiles ─────────────────────────────────────────────────────

    @Test
    fun `empty agents dir returns empty list`() = runTest {
        assertTrue(WorkspaceLoader(tmpDir).loadAgentProfiles().isEmpty())
    }

    @Test
    fun `parses agent profile with triggers`() = runTest {
        val agentsDir = File(tmpDir, "agents").also { it.mkdirs() }
        File(agentsDir, "researcher.md").writeText(
            "---\nname: Researcher\ndescription: Deep research\ntriggers: research, look up, who is\nenabled: true\n---\nYou are a researcher."
        )
        val profiles = WorkspaceLoader(tmpDir).loadAgentProfiles()
        assertEquals(1, profiles.size)
        assertEquals("Researcher", profiles[0].name)
        assertEquals(listOf("research", "look up", "who is"), profiles[0].triggers)
        assertEquals("You are a researcher.", profiles[0].systemPromptExtension)
    }

    @Test
    fun `disabled agent profile is excluded`() = runTest {
        val agentsDir = File(tmpDir, "agents").also { it.mkdirs() }
        File(agentsDir, "disabled.md").writeText(
            "---\nname: Disabled\ntriggers: foo\nenabled: false\n---\nDisabled profile."
        )
        assertTrue(WorkspaceLoader(tmpDir).loadAgentProfiles().isEmpty())
    }

    // ── fallback ──────────────────────────────────────────────────────────────

    @Test
    fun `falls back to global soul when agent dir has none`() = runTest {
        val global = File(tmpDir, "global").also { it.mkdirs() }
        val agent  = File(tmpDir, "agent").also { it.mkdirs() }
        File(global, "Soul.md").writeText("global soul")
        val loader = WorkspaceLoader(agent, fallbackDir = global)
        assertEquals("global soul", loader.loadSoul())
    }

    @Test
    fun `agent soul takes precedence over global`() = runTest {
        val global = File(tmpDir, "global").also { it.mkdirs() }
        val agent  = File(tmpDir, "agent").also { it.mkdirs() }
        File(global, "Soul.md").writeText("global soul")
        File(agent,  "Soul.md").writeText("agent soul")
        val loader = WorkspaceLoader(agent, fallbackDir = global)
        assertEquals("agent soul", loader.loadSoul())
    }

    @Test
    fun `loadSkillManifest falls back to global skills when agent dir has none`() = runTest {
        val global = File(tmpDir, "global").also { it.mkdirs() }
        val agent  = File(tmpDir, "agent").also { it.mkdirs() }
        val globalSkills = File(global, "skills").also { it.mkdirs() }
        File(globalSkills, "deploy.md").writeText("---\nname: Deploy\ndescription: Deploy app\nenabled: true\n---\nbody")
        val loader = WorkspaceLoader(agent, fallbackDir = global)
        val entries = loader.loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("Deploy", entries[0].name)
    }

    // ── loadSkillManifest ─────────────────────────────────────────────────────

    @Test
    fun `loadSkillManifest returns PROSE entry for md skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "deploy.md").writeText(
            "---\nname: Deploy to prod\ndescription: Ships the JAR\nenabled: true\n---\nFull body here"
        )
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("Deploy to prod", entries[0].name)
        assertEquals("Ships the JAR", entries[0].description)
        assertEquals(SkillType.PROSE, entries[0].type)
        assertEquals("deploy.md", entries[0].fileName)
    }

    @Test
    fun `loadSkillManifest returns EXECUTABLE entry for sh skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "sync.sh").writeText(
            "#!/usr/bin/env bash\n# name: Sync configs\n# description: Rsyncs dotfiles\n# triggers: sync\necho done"
        )
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("Sync configs", entries[0].name)
        assertEquals("Rsyncs dotfiles", entries[0].description)
        assertEquals(SkillType.EXECUTABLE, entries[0].type)
        assertEquals("sync.sh", entries[0].fileName)
    }

    @Test
    fun `loadSkillManifest returns EXECUTABLE entry for py skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "analyze.py").writeText(
            "#!/usr/bin/env python3\n# name: Analyze logs\n# description: Parses log files\nprint('done')"
        )
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("Analyze logs", entries[0].name)
        assertEquals(SkillType.EXECUTABLE, entries[0].type)
        assertEquals("analyze.py", entries[0].fileName)
    }

    @Test
    fun `loadSkillManifest excludes disabled md skills`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "off.md").writeText("---\nname: Off\ndescription: Disabled\nenabled: false\n---\nbody")
        File(skillsDir, "on.md").writeText("---\nname: On\ndescription: Enabled\nenabled: true\n---\nbody")
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("On", entries[0].name)
    }

    @Test
    fun `loadSkillManifest excludes disabled sh skills`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "off.sh").writeText("#!/bin/bash\n# name: Off Script\n# description: Disabled\n# enabled: false\necho done")
        File(skillsDir, "on.sh").writeText("#!/bin/bash\n# name: On Script\n# description: Enabled\necho done")
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        assertEquals("On Script", entries[0].name)
    }

    @Test
    fun `loadSkillManifest does not include skill body`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "big.md").writeText("---\nname: Big\ndescription: Desc\n---\nVery long body content here")
        val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
        assertEquals(1, entries.size)
        // SkillManifestEntry has no body field — just verifying the type
        assertFalse(entries[0] is SkillEntry)
    }

    @Test
    fun `loadSkillManifest returns empty list when skills dir absent`() = runTest {
        assertTrue(WorkspaceLoader(tmpDir).loadSkillManifest().isEmpty())
    }

    // ── consolidation ─────────────────────────────────────────────────────────

    @Test
    fun `setUserField triggers consolidation when USER_md exceeds 2000 chars`() = runTest {
        val llm = mockk<com.assistant.ports.LlmPort>()
        coEvery { llm.complete(any()) } returns "name: Timur"

        val bigContent = "key: " + "x".repeat(2000) + "\n"
        File(tmpDir, "USER.md").writeText(bigContent)

        WorkspaceLoader(tmpDir, consolidationLlm = llm).setUserField("new", "val")

        coVerify(exactly = 1) { llm.complete(any()) }
        assertEquals("name: Timur", File(tmpDir, "USER.md").readText())
    }

    @Test
    fun `setUserField does not consolidate when USER_md is under 2000 chars`() = runTest {
        val llm = mockk<com.assistant.ports.LlmPort>()
        File(tmpDir, "USER.md").writeText("name: Timur\n")

        WorkspaceLoader(tmpDir, consolidationLlm = llm).setUserField("lang", "Kotlin")

        coVerify(exactly = 0) { llm.complete(any()) }
    }

    @Test
    fun `setUserField does not consolidate when consolidationLlm is null`() = runTest {
        val bigContent = "key: " + "x".repeat(2000) + "\n"
        File(tmpDir, "USER.md").writeText(bigContent)
        WorkspaceLoader(tmpDir).setUserField("k", "v")
        assertTrue(File(tmpDir, "USER.md").readText().contains("k: v"))
    }

    @Test
    fun `appendToSoul triggers consolidation when Soul_md exceeds 2000 chars`() = runTest {
        val llm = mockk<com.assistant.ports.LlmPort>()
        coEvery { llm.complete(any()) } returns "Consolidated soul."

        val bigSoul = "soul content " + "x".repeat(2000)
        File(tmpDir, "Soul.md").writeText(bigSoul)

        WorkspaceLoader(tmpDir, consolidationLlm = llm).appendToSoul("New insight.")

        coVerify(exactly = 1) { llm.complete(any()) }
        assertEquals("Consolidated soul.", File(tmpDir, "Soul.md").readText())
    }
}
