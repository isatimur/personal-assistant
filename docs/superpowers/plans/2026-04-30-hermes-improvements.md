# Hermes-Inspired Improvements Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add frozen system prompt caching, bounded USER.md/Soul.md consolidation, a hybrid skill system (prose + executable scripts), and a per-task skill extraction plugin.

**Architecture:** Each feature is self-contained and can be merged independently. `WorkspaceLoader` gains skill manifest loading and LLM-triggered consolidation. `ContextAssembler` gains a `ConcurrentHashMap` session cache. A new `SkillTool` in the `tools` module provides `skill_list`, `skill_view`, and `skill_run`. A new `SkillExtractionPlugin` fires post-response to capture reusable skills in real time.

**Tech Stack:** Kotlin coroutines (`ConcurrentHashMap`, `Mutex`, `CoroutineScope`), JUnit 5 + MockK, `ProcessBuilder` for script execution, `kotlinx.serialization.json` for env-var parsing.

---

## File Map

| File | Change |
|---|---|
| `core/src/main/kotlin/com/assistant/workspace/WorkspaceLoader.kt` | Add `SkillType`, `SkillManifestEntry`, `loadSkillManifest()`, `consolidationLlm` param, `consolidateIfNeeded()`, mutex on `setUserField` |
| `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt` | Add `FrozenContext` cache, `buildFrozenContext()`, restructure `build()` |
| `tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt` | **New** — `ToolPort` with `skill_list`, `skill_view`, `skill_run` |
| `core/src/main/kotlin/com/assistant/agent/SkillExtractionPlugin.kt` | **New** — `EnginePlugin` that extracts skills post-response |
| `app/src/main/kotlin/com/assistant/Main.kt` | Wire `SkillTool`, `SkillExtractionPlugin`, `consolidationLlm` |
| `core/src/test/kotlin/com/assistant/workspace/WorkspaceLoaderTest.kt` | Add manifest + consolidation tests |
| `core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt` | Update skill/profile tests + add cache tests |
| `tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt` | **New** |
| `core/src/test/kotlin/com/assistant/agent/SkillExtractionPluginTest.kt` | **New** |

---

## Task 1: WorkspaceLoader — skill manifest types and `loadSkillManifest()`

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/workspace/WorkspaceLoader.kt`
- Test: `core/src/test/kotlin/com/assistant/workspace/WorkspaceLoaderTest.kt`

- [ ] **Step 1: Write failing tests for `loadSkillManifest()`**

Add to `WorkspaceLoaderTest.kt` inside the class (after existing tests):

```kotlin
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
fun `loadSkillManifest excludes disabled md skills`() = runTest {
    val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
    File(skillsDir, "off.md").writeText("---\nname: Off\ndescription: Disabled\nenabled: false\n---\nbody")
    File(skillsDir, "on.md").writeText("---\nname: On\ndescription: Enabled\nenabled: true\n---\nbody")
    val entries = WorkspaceLoader(tmpDir).loadSkillManifest()
    assertEquals(1, entries.size)
    assertEquals("On", entries[0].name)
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
```

- [ ] **Step 2: Run tests to verify they fail**

```bash
./gradlew :core:test --tests "com.assistant.workspace.WorkspaceLoaderTest" 2>&1 | tail -20
```

Expected: compile error — `SkillType`, `SkillManifestEntry`, `loadSkillManifest` not defined yet.

- [ ] **Step 3: Add `SkillType`, `SkillManifestEntry` and `loadSkillManifest()` to `WorkspaceLoader.kt`**

In `WorkspaceLoader.kt`, add after the existing `data class SkillEntry(...)` line (around line 12):

```kotlin
enum class SkillType { PROSE, EXECUTABLE }

data class SkillManifestEntry(
    val name: String,
    val description: String,
    val type: SkillType,
    val fileName: String
)
```

Then add this method inside the `WorkspaceLoader` class, after `loadSkills()`:

```kotlin
suspend fun loadSkillManifest(): List<SkillManifestEntry> = withContext(Dispatchers.IO) {
    val dir = File(workspaceDir, "skills")
    if (!dir.exists() || !dir.isDirectory) return@withContext fallback?.loadSkillManifest() ?: emptyList()
    val entries = dir.listFiles { f -> f.isFile && (f.name.endsWith(".md") || f.name.endsWith(".sh") || f.name.endsWith(".py")) }
        ?.sortedBy { it.name }
        ?.mapNotNull { file ->
            when {
                file.name.endsWith(".md") -> parseManifestFromMd(file)
                else -> parseManifestFromScript(file)
            }
        }
        ?: emptyList()
    if (entries.isNotEmpty()) entries else fallback?.loadSkillManifest() ?: emptyList()
}

private fun parseManifestFromMd(file: File): SkillManifestEntry? {
    val fm = parseFrontmatter(file.readText())
    val enabled = fm.meta["enabled"]?.lowercase() != "false"
    if (!enabled) return null
    val name = fm.meta["name"] ?: file.nameWithoutExtension
    val description = fm.meta["description"] ?: ""
    return SkillManifestEntry(name, description, SkillType.PROSE, file.name)
}

private fun parseManifestFromScript(file: File): SkillManifestEntry? {
    val meta = mutableMapOf<String, String>()
    for (line in file.readLines().take(15)) {
        val stripped = line.trimStart().removePrefix("#").trim()
        val colon = stripped.indexOf(':')
        if (colon < 0) continue
        val key = stripped.substring(0, colon).trim()
        val value = stripped.substring(colon + 1).trim()
        if (key in listOf("name", "description", "triggers", "enabled")) meta[key] = value
    }
    val enabled = meta["enabled"]?.lowercase() != "false"
    if (!enabled) return null
    val name = meta["name"] ?: file.nameWithoutExtension
    val description = meta["description"] ?: ""
    return SkillManifestEntry(name, description, SkillType.EXECUTABLE, file.name)
}
```

- [ ] **Step 4: Run tests to verify they pass**

```bash
./gradlew :core:test --tests "com.assistant.workspace.WorkspaceLoaderTest" 2>&1 | tail -20
```

Expected: all WorkspaceLoaderTest tests pass.

- [ ] **Step 5: Commit**

```bash
git checkout -b feature/hermes-improvements
git add core/src/main/kotlin/com/assistant/workspace/WorkspaceLoader.kt \
        core/src/test/kotlin/com/assistant/workspace/WorkspaceLoaderTest.kt
git commit -m "feat: add SkillManifestEntry and loadSkillManifest() to WorkspaceLoader"
```

---

## Task 2: ContextAssembler — switch to manifest + frozen session cache

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt`
- Test: `core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt`

- [ ] **Step 1: Update existing skill and agent-profile tests, add cache tests**

In `ContextAssemblerTest.kt`:

Replace the `skills appear in system prompt` test (around line 98) with:

```kotlin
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
```

Replace the `matched agent profile appears in system prompt` test (around line 159) with:

```kotlin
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
```

Replace the `no agent profile injected when no trigger matches` test (around line 179) with:

```kotlin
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
```

Add these new cache tests at the end of the class:

```kotlin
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

    coVerify(exactly = 1) { workspaceMock.loadSoul() }
    coVerify(exactly = 1) { workspaceMock.loadUser() }
    coVerify(exactly = 1) { workspaceMock.loadSkillManifest() }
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
}
```

- [ ] **Step 2: Run tests to verify new ones fail**

```bash
./gradlew :core:test --tests "com.assistant.agent.ContextAssemblerTest" 2>&1 | tail -30
```

Expected: cache tests fail (method doesn't exist yet), skill body test now passes with old code (will flip after implementation).

- [ ] **Step 3: Rewrite `ContextAssembler.kt`**

Replace the entire file content:

```kotlin
package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.workspace.AgentIdentity
import com.assistant.workspace.SkillManifestEntry
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

class ContextAssembler(
    private val memory: MemoryPort,
    private val toolRegistry: ToolRegistry,
    private val windowSize: Int = 20,
    private val searchLimit: Int = 5,
    private val workspace: WorkspaceLoader = WorkspaceLoader()
) {
    private data class FrozenContext(
        val systemPrompt: String,
        val agentProfiles: List<AgentProfile>
    )

    private val frozenContexts = ConcurrentHashMap<String, FrozenContext>()

    suspend fun build(session: Session, currentMessage: Message): List<ChatMessage> {
        val frozen = frozenContexts.getOrPut(session.id) { buildFrozenContext(session) }

        val history = memory.history(session.id, windowSize)
        val relevant = memory.search(session.userId, currentMessage.text, searchLimit)
        val matchedProfile = AgentRouter.route(currentMessage.text, frozen.agentProfiles)

        return buildList {
            add(ChatMessage("system", frozen.systemPrompt))
            // Per-message context injected as synthetic exchange to preserve system prompt stability
            if (relevant.isNotEmpty()) {
                val relevantText = "Relevant past context:\n" + relevant.joinToString("\n")
                add(ChatMessage("user", relevantText))
                add(ChatMessage("assistant", "Understood, I'll keep that context in mind."))
            }
            if (matchedProfile != null) {
                add(ChatMessage("user", "Active mode: ${matchedProfile.name}\n${matchedProfile.systemPromptExtension}"))
                add(ChatMessage("assistant", "Understood, switching to ${matchedProfile.name} mode."))
            }
            history.forEach { msg ->
                add(ChatMessage(if (msg.sender == session.userId) "user" else "assistant", msg.text))
            }
            add(ChatMessage("user", currentMessage.text, currentMessage.imageUrl))
        }
    }

    private suspend fun buildFrozenContext(session: Session): FrozenContext {
        data class Ctx(
            val bootstrap: String?,
            val identity: AgentIdentity?,
            val soul: String?,
            val user: String?,
            val skills: List<SkillManifestEntry>,
            val facts: List<String>,
            val agentProfiles: List<AgentProfile>
        )

        val ctx = coroutineScope {
            val b  = async { workspace.loadBootstrap() }
            val i  = async { workspace.loadIdentity() }
            val s  = async { workspace.loadSoul() }
            val u  = async { workspace.loadUser() }
            val sk = async { workspace.loadSkillManifest() }
            val f  = async { memory.facts(session.userId) }
            val ap = async { workspace.loadAgentProfiles() }
            Ctx(b.await(), i.await(), s.await(), u.await(), sk.await(), f.await(), ap.await())
        }

        val systemPrompt = buildString {
            if (ctx.bootstrap != null) { appendLine(ctx.bootstrap); appendLine() }
            if (ctx.identity != null) {
                appendLine("Your name is ${ctx.identity.name} ${ctx.identity.emoji}. Your vibe: ${ctx.identity.vibe}.")
                appendLine()
            }
            if (ctx.soul != null) { appendLine(ctx.soul); appendLine() }
            else { appendLine("You are a personal AI assistant running locally. Use tools to take real actions."); appendLine() }
            if (ctx.user != null) { appendLine("## About you:"); appendLine(ctx.user); appendLine() }
            appendLine("Available tools:\n${toolRegistry.describe()}")
            if (ctx.skills.isNotEmpty()) {
                appendLine(); appendLine("## Skills")
                ctx.skills.forEach { skill ->
                    appendLine("- ${skill.name} [${skill.type.name.lowercase()}]: ${skill.description}")
                }
            }
            if (ctx.facts.isNotEmpty()) {
                appendLine("\nKnown facts about this user:")
                ctx.facts.forEach { appendLine("- $it") }
            }
        }

        return FrozenContext(systemPrompt, ctx.agentProfiles)
    }
}
```

- [ ] **Step 4: Run all core tests**

```bash
./gradlew :core:test 2>&1 | tail -30
```

Expected: all tests pass, including new cache tests and updated skill/profile tests.

- [ ] **Step 5: Commit**

```bash
git add core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt \
        core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt
git commit -m "feat: add frozen session prompt cache and switch skills to manifest in ContextAssembler"
```

---

## Task 3: SkillTool — `skill_list` and `skill_view`

**Files:**
- Create: `tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt`
- Create: `tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt`

- [ ] **Step 1: Write failing tests**

Create `tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt`:

```kotlin
package com.assistant.tools.skill

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.workspace.SkillType
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SkillToolTest {

    @TempDir
    lateinit var tmpDir: File

    private fun tool() = SkillTool(WorkspaceLoader(tmpDir))

    private fun call(name: String, vararg args: Pair<String, String>) =
        ToolCall(name, args.toMap())

    @Test
    fun `skill_list returns empty message when no skills`() = runTest {
        val result = tool().execute(call("skill_list"))
        assertTrue(result is Observation.Success)
        assertTrue((result as Observation.Success).result.contains("No skills"))
    }

    @Test
    fun `skill_list returns prose and executable entries`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "deploy.md").writeText("---\nname: Deploy\ndescription: Deploy app\nenabled: true\n---\nBody")
        File(skillsDir, "sync.sh").writeText("#!/bin/bash\n# name: Sync\n# description: Sync files\necho done")

        val result = tool().execute(call("skill_list")) as Observation.Success
        assertTrue(result.result.contains("Deploy"))
        assertTrue(result.result.contains("[prose]"))
        assertTrue(result.result.contains("Sync"))
        assertTrue(result.result.contains("[executable]"))
    }

    @Test
    fun `skill_view returns prose body for md skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "deploy.md").writeText("---\nname: Deploy\ndescription: Deploy app\nenabled: true\n---\nStep 1: build. Step 2: ship.")

        val result = tool().execute(call("skill_view", "skill_name" to "Deploy")) as Observation.Success
        assertTrue(result.result.contains("Step 1: build"))
    }

    @Test
    fun `skill_view returns script source for sh skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "sync.sh").writeText("#!/bin/bash\n# name: Sync\n# description: Sync\nrsync -av src/ dest/")

        val result = tool().execute(call("skill_view", "skill_name" to "Sync")) as Observation.Success
        assertTrue(result.result.contains("rsync"))
    }

    @Test
    fun `skill_view returns error for unknown skill`() = runTest {
        val result = tool().execute(call("skill_view", "skill_name" to "nonexistent"))
        assertTrue(result is Observation.Error)
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

```bash
./gradlew :tools:test --tests "com.assistant.tools.skill.SkillToolTest" 2>&1 | tail -20
```

Expected: compile error — `SkillTool` not defined yet.

- [ ] **Step 3: Create `SkillTool.kt`**

Create `tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt`:

```kotlin
package com.assistant.tools.skill

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class SkillTool(private val workspace: WorkspaceLoader) : ToolPort {

    override val name = "skill"
    override val description = "Browse and execute skills. Use skill_list to see all, skill_view to read, skill_run to execute scripts."

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "skill_list",
            description = "List all available skills with names, types (prose/executable), and descriptions",
            params = emptyList()
        ),
        CommandSpec(
            name = "skill_view",
            description = "View the full content or script source of a named skill",
            params = listOf(
                ParamSpec("skill_name", "string", "Exact name of the skill to view")
            )
        ),
        CommandSpec(
            name = "skill_run",
            description = "Execute an executable skill (.sh or .py) directly. Prose skills cannot be run.",
            params = listOf(
                ParamSpec("skill_name", "string", "Exact name of the executable skill to run"),
                ParamSpec("env", "string", "Optional JSON object of env vars, e.g. {\"TARGET\":\"prod\"}", required = false)
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = when (call.name) {
        "skill_list" -> skillList()
        "skill_view" -> {
            val name = call.arguments["skill_name"]?.toString()
                ?: return Observation.Error("Missing 'skill_name'")
            skillView(name)
        }
        "skill_run" -> {
            val name = call.arguments["skill_name"]?.toString()
                ?: return Observation.Error("Missing 'skill_name'")
            skillRun(name, call.arguments["env"]?.toString())
        }
        else -> Observation.Error("Unknown skill command: ${call.name}")
    }

    private suspend fun skillList(): Observation {
        val entries = workspace.loadSkillManifest()
        if (entries.isEmpty()) return Observation.Success("No skills available.")
        val text = entries.joinToString("\n") { "- ${it.name} [${it.type.name.lowercase()}]: ${it.description}" }
        return Observation.Success(text)
    }

    private suspend fun skillView(skillName: String): Observation {
        val entry = workspace.loadSkillManifest().find { it.name.equals(skillName, ignoreCase = true) }
            ?: return Observation.Error("Skill not found: $skillName")
        return withContext(Dispatchers.IO) {
            val file = File(workspace.workspaceDir, "skills/${entry.fileName}")
            Observation.Success(file.readText())
        }
    }

    // skill_run is added in Task 4
    private suspend fun skillRun(skillName: String, envJson: String?): Observation =
        Observation.Error("skill_run not yet implemented")
}
```

- [ ] **Step 4: Run tests to verify they pass**

```bash
./gradlew :tools:test --tests "com.assistant.tools.skill.SkillToolTest" 2>&1 | tail -20
```

Expected: all 5 tests pass.

- [ ] **Step 5: Commit**

```bash
git add tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt \
        tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt
git commit -m "feat: add SkillTool with skill_list and skill_view commands"
```

---

## Task 4: SkillTool — `skill_run` command

**Files:**
- Modify: `tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt`
- Modify: `tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt`

- [ ] **Step 1: Write failing tests for `skill_run`**

Add to `SkillToolTest.kt`:

```kotlin
@Test
fun `skill_run executes sh script and returns stdout`() = runTest {
    val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
    val script = File(skillsDir, "greet.sh").also {
        it.writeText("#!/bin/bash\n# name: Greet\n# description: Says hello\necho \"hello from skill\"")
        it.setExecutable(true)
    }

    val result = tool().execute(call("skill_run", "skill_name" to "Greet")) as Observation.Success
    assertTrue(result.result.contains("hello from skill"))
}

@Test
fun `skill_run passes env vars to script`() = runTest {
    val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
    File(skillsDir, "envtest.sh").also {
        it.writeText("#!/bin/bash\n# name: EnvTest\n# description: Prints env\necho \"TARGET=\$TARGET\"")
        it.setExecutable(true)
    }

    val result = tool().execute(call("skill_run", "skill_name" to "EnvTest", "env" to "{\"TARGET\":\"prod\"}")) as Observation.Success
    assertTrue(result.result.contains("TARGET=prod"))
}

@Test
fun `skill_run rejects path traversal`() = runTest {
    val result = tool().execute(call("skill_run", "skill_name" to "../etc/passwd"))
    assertTrue(result is Observation.Error)
    assertTrue((result as Observation.Error).message.contains("Invalid"))
}

@Test
fun `skill_run returns error for prose skill`() = runTest {
    val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
    File(skillsDir, "prose.md").writeText("---\nname: MyProse\ndescription: A prose skill\nenabled: true\n---\nDo things manually.")

    val result = tool().execute(call("skill_run", "skill_name" to "MyProse"))
    assertTrue(result is Observation.Error)
    assertTrue((result as Observation.Error).message.contains("prose"))
}

@Test
fun `skill_run returns error for unknown skill`() = runTest {
    val result = tool().execute(call("skill_run", "skill_name" to "doesnotexist"))
    assertTrue(result is Observation.Error)
}
```

- [ ] **Step 2: Run tests to verify they fail**

```bash
./gradlew :tools:test --tests "com.assistant.tools.skill.SkillToolTest" 2>&1 | tail -20
```

Expected: the new `skill_run` tests fail (currently returns "not yet implemented").

- [ ] **Step 3: Implement `skillRun` in `SkillTool.kt`**

Replace the stub `skillRun` method and add the `parseEnvJson` helper:

```kotlin
private suspend fun skillRun(skillName: String, envJson: String?): Observation {
    if (skillName.contains("..") || skillName.contains("/")) {
        return Observation.Error("Invalid skill name '$skillName': path traversal not allowed")
    }
    val entry = workspace.loadSkillManifest().find { it.name.equals(skillName, ignoreCase = true) }
        ?: return Observation.Error("Skill not found: $skillName")
    if (entry.type != com.assistant.workspace.SkillType.EXECUTABLE) {
        return Observation.Error("'$skillName' is a prose skill and cannot be run directly. Use skill_view to read it.")
    }
    val envVars = parseEnvJson(envJson)
        ?: return Observation.Error("Invalid env JSON: $envJson")

    return withContext(Dispatchers.IO) {
        val file = File(workspace.workspaceDir, "skills/${entry.fileName}")
        runCatching {
            val interpreter = if (entry.fileName.endsWith(".py")) "python3" else "/bin/bash"
            val pb = ProcessBuilder(interpreter, file.absolutePath)
                .redirectErrorStream(true)
            pb.environment().putAll(envVars)
            val process = pb.start()
            val completed = process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                return@runCatching Observation.Error("Skill '$skillName' timed out after 120s")
            }
            val output = process.inputStream.bufferedReader().readText()
            if (process.exitValue() == 0) Observation.Success(output.ifBlank { "(no output)" })
            else Observation.Error("Skill '$skillName' exited with code ${process.exitValue()}:\n$output")
        }.getOrElse { Observation.Error("Failed to run skill '$skillName': ${it.message}") }
    }
}

private fun parseEnvJson(json: String?): Map<String, String>? {
    if (json.isNullOrBlank()) return emptyMap()
    return runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(json)
            .jsonObject
            .mapValues { (_, v) -> v.jsonPrimitive.content }
    }.getOrElse { return null }
}
```

Also add the missing imports at the top of the file:

```kotlin
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
```

- [ ] **Step 4: Run all `tools` tests**

```bash
./gradlew :tools:test 2>&1 | tail -20
```

Expected: all tests pass.

- [ ] **Step 5: Commit**

```bash
git add tools/src/main/kotlin/com/assistant/tools/skill/SkillTool.kt \
        tools/src/test/kotlin/com/assistant/tools/skill/SkillToolTest.kt
git commit -m "feat: add skill_run command to SkillTool with path-traversal protection"
```

---

## Task 5: WorkspaceLoader — bounded USER.md and Soul.md with LLM consolidation

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/workspace/WorkspaceLoader.kt`
- Modify: `core/src/test/kotlin/com/assistant/workspace/WorkspaceLoaderTest.kt`

- [ ] **Step 1: Write failing tests**

Add to `WorkspaceLoaderTest.kt`:

```kotlin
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
    // No exception, no LLM call — just writes normally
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
```

- [ ] **Step 2: Run tests to verify they fail**

```bash
./gradlew :core:test --tests "com.assistant.workspace.WorkspaceLoaderTest" 2>&1 | tail -20
```

Expected: compile error — `consolidationLlm` parameter not defined yet.

- [ ] **Step 3: Update `WorkspaceLoader.kt`**

Update the class constructor signature (line 13):

```kotlin
class WorkspaceLoader(
    val workspaceDir: File = File(System.getProperty("user.home"), ".assistant"),
    private val fallbackDir: File? = null,
    private val consolidationLlm: LlmPort? = null
) {
```

Add the import at the top of the file:

```kotlin
import com.assistant.ports.ChatMessage
import com.assistant.ports.LlmPort
```

Replace `setUserField` (currently around line 110) to add mutex and consolidation:

```kotlin
suspend fun setUserField(key: String, value: String): Unit = writeMutex.withLock {
    withContext(Dispatchers.IO) {
        val file = File(workspaceDir, "USER.md")
        val existing = if (file.exists()) file.readText() else ""
        val lines = existing.lines().toMutableList()
        val idx = lines.indexOfFirst { it.trimStart().startsWith("$key:") }
        if (idx >= 0) {
            lines[idx] = "$key: $value"
        } else {
            lines.add("$key: $value")
        }
        val result = lines.dropLastWhile { it.isBlank() }.joinToString("\n") + "\n"
        file.parentFile?.mkdirs()
        file.writeText(result)
    }
    consolidateIfNeeded(File(workspaceDir, "USER.md"))
}
```

Update `appendToSoul` (currently around line 126) to add consolidation after the write:

```kotlin
suspend fun appendToSoul(text: String): Unit = writeMutex.withLock {
    withContext(Dispatchers.IO) {
        val file = File(workspaceDir, "Soul.md")
        val existing = if (file.exists()) file.readText() else ""
        if (existing.contains(text.trim())) return@withContext
        file.parentFile?.mkdirs()
        file.writeText(existing.trimEnd() + "\n\n" + text.trim() + "\n")
    }
    consolidateIfNeeded(File(workspaceDir, "Soul.md"))
}
```

Add `consolidateIfNeeded` as a private method inside the class (after `appendToSoul`):

```kotlin
private suspend fun consolidateIfNeeded(file: File, maxChars: Int = 2000) {
    val llm = consolidationLlm ?: return
    withContext(Dispatchers.IO) {
        if (!file.exists() || file.readText().length < maxChars) return@withContext
        val content = file.readText()
        val consolidated = llm.complete(listOf(
            ChatMessage(
                role = "user",
                content = "The following file has grown too large. Consolidate it: merge related entries, " +
                    "remove duplicates, keep only high-signal facts. Output only the raw consolidated content, no commentary.\n\n$content"
            )
        ))
        file.writeText(consolidated)
    }
}
```

- [ ] **Step 4: Run all workspace tests**

```bash
./gradlew :core:test --tests "com.assistant.workspace.WorkspaceLoaderTest" 2>&1 | tail -20
```

Expected: all tests pass, including the 4 new consolidation tests.

- [ ] **Step 5: Commit**

```bash
git add core/src/main/kotlin/com/assistant/workspace/WorkspaceLoader.kt \
        core/src/test/kotlin/com/assistant/workspace/WorkspaceLoaderTest.kt
git commit -m "feat: add LLM consolidation for USER.md and Soul.md in WorkspaceLoader"
```

---

## Task 6: SkillExtractionPlugin

**Files:**
- Create: `core/src/main/kotlin/com/assistant/agent/SkillExtractionPlugin.kt`
- Create: `core/src/test/kotlin/com/assistant/agent/SkillExtractionPluginTest.kt`

- [ ] **Step 1: Write failing tests**

Create `core/src/test/kotlin/com/assistant/agent/SkillExtractionPluginTest.kt`:

```kotlin
package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.workspace.WorkspaceLoader
import io.mockk.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SkillExtractionPluginTest {

    @TempDir
    lateinit var tmpDir: File

    private val llm = mockk<LlmPort>()
    private val memory = mockk<MemoryPort>()
    private val session = Session("s1", "user1", Channel.TELEGRAM)

    private fun plugin(scope: TestScope) = SkillExtractionPlugin(llm, memory, WorkspaceLoader(tmpDir), scope)

    @Test
    fun `does not call LLM when steps is 1`() = runTest {
        val plugin = plugin(this)
        plugin.onResponse(session, "Hello!", steps = 1)
        coVerify(exactly = 0) { llm.complete(any()) }
    }

    @Test
    fun `does not save skill when LLM returns NO_SKILL`() = runTest {
        coEvery { memory.history(any(), any()) } returns listOf(
            Message("user1", "run my deploy script", Channel.TELEGRAM),
            Message("assistant", "Done, deployed.", Channel.TELEGRAM)
        )
        coEvery { llm.complete(any()) } returns "NO_SKILL"

        val workspace = WorkspaceLoader(tmpDir)
        val plugin = SkillExtractionPlugin(llm, memory, workspace, this)
        plugin.onResponse(session, "Done, deployed.", steps = 3)
        testScheduler.advanceUntilIdle()

        assertTrue(File(tmpDir, "skills").let { !it.exists() || it.listFiles().isNullOrEmpty() })
    }

    @Test
    fun `saves skill when LLM returns valid draft`() = runTest {
        coEvery { memory.history(any(), any()) } returns listOf(
            Message("user1", "deploy to prod", Channel.TELEGRAM),
            Message("assistant", "Deployed using rsync.", Channel.TELEGRAM)
        )
        coEvery { llm.complete(any()) } returns """
            name: deploy-to-prod
            description: Deploys the app to production via rsync
            triggers: deploy, ship to prod
            body:
              - Run ./gradlew shadowJar
              - rsync the JAR to server
        """.trimIndent()

        val workspace = WorkspaceLoader(tmpDir)
        val plugin = SkillExtractionPlugin(llm, memory, workspace, this)
        plugin.onResponse(session, "Deployed.", steps = 2)
        testScheduler.advanceUntilIdle()

        val skillsDir = File(tmpDir, "skills")
        assertTrue(skillsDir.exists())
        val files = skillsDir.listFiles()
        assertNotNull(files)
        assertTrue(files!!.any { it.name.contains("deploy") })
    }

    @Test
    fun `does not crash when LLM throws`() = runTest {
        coEvery { memory.history(any(), any()) } returns emptyList()
        coEvery { llm.complete(any()) } throws RuntimeException("LLM unavailable")

        val plugin = plugin(this)
        // Should not propagate exception
        assertDoesNotThrow {
            plugin.onResponse(session, "response", steps = 2)
            testScheduler.advanceUntilIdle()
        }
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

```bash
./gradlew :core:test --tests "com.assistant.agent.SkillExtractionPluginTest" 2>&1 | tail -20
```

Expected: compile error — `SkillExtractionPlugin` not defined yet.

- [ ] **Step 3: Create `SkillExtractionPlugin.kt`**

Create `core/src/main/kotlin/com/assistant/agent/SkillExtractionPlugin.kt`:

```kotlin
package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.logging.Logger

class SkillExtractionPlugin(
    private val llm: LlmPort,
    private val memory: MemoryPort,
    private val workspace: WorkspaceLoader,
    private val scope: CoroutineScope
) : EnginePlugin {

    private val logger = Logger.getLogger(SkillExtractionPlugin::class.java.name)

    override val name = "skill-extraction"

    override suspend fun onResponse(session: Session, text: String, steps: Int) {
        if (steps <= 1) return
        scope.launch {
            runCatching { tryExtract(session) }
                .onFailure { logger.warning("Skill extraction failed for session ${session.id}: ${it.message}") }
        }
    }

    private suspend fun tryExtract(session: Session) {
        val history = memory.history(session.id, 6)
        val existingSkills = workspace.loadSkillManifest().map { it.name }

        val conversation = history.joinToString("\n") { msg ->
            val role = if (msg.sender == "assistant") "ASSISTANT" else "USER"
            "$role: ${msg.text.take(300)}"
        }
        val existingList = if (existingSkills.isEmpty()) "(none)" else existingSkills.joinToString(", ")

        val prompt = buildString {
            appendLine("Here is a recent assistant conversation where tools were used:")
            appendLine()
            appendLine(conversation)
            appendLine()
            appendLine("Existing skills: $existingList")
            appendLine()
            appendLine("Was the approach above novel, non-trivial, and reusable — and NOT already covered by an existing skill?")
            appendLine("If YES, output the skill in EXACTLY this format:")
            appendLine("name: snake_case_name")
            appendLine("description: one sentence")
            appendLine("triggers: phrase1, phrase2")
            appendLine("body:")
            appendLine("  - step 1")
            appendLine("  - step 2")
            appendLine()
            appendLine("If NO, output exactly: NO_SKILL")
        }

        val response = llm.complete(listOf(ChatMessage("user", prompt)))

        if (response.trim() == "NO_SKILL" || response.isBlank()) return

        val draft = parseSkillDraft(response) ?: run {
            logger.warning("Skill extraction: could not parse LLM response for session ${session.id}")
            return
        }

        workspace.saveSkill(
            name = draft.name,
            description = draft.description,
            triggers = draft.triggers,
            body = draft.body
        )
        logger.info("Extracted and saved skill: ${draft.name}")
    }

    private fun parseSkillDraft(response: String): NewSkillDraft? {
        var name = ""
        var description = ""
        var triggers = listOf<String>()
        val bodyLines = mutableListOf<String>()
        var inBody = false

        for (line in response.lines()) {
            when {
                line.startsWith("name:") && !inBody -> name = line.removePrefix("name:").trim()
                line.startsWith("description:") && !inBody -> description = line.removePrefix("description:").trim()
                line.startsWith("triggers:") && !inBody -> {
                    triggers = line.removePrefix("triggers:").trim()
                        .split(",").map { it.trim() }.filter { it.isNotBlank() }
                }
                line.startsWith("body:") && !inBody -> inBody = true
                inBody && (line.startsWith("  ") || line.startsWith("\t")) -> bodyLines.add(line.trimStart())
                inBody && line.isBlank() -> { /* skip */ }
                inBody -> inBody = false
            }
        }

        if (name.isBlank()) return null
        return NewSkillDraft(name, description, triggers, bodyLines.joinToString("\n"))
    }
}
```

- [ ] **Step 4: Run all core tests**

```bash
./gradlew :core:test 2>&1 | tail -30
```

Expected: all tests pass including the 4 new plugin tests.

- [ ] **Step 5: Commit**

```bash
git add core/src/main/kotlin/com/assistant/agent/SkillExtractionPlugin.kt \
        core/src/test/kotlin/com/assistant/agent/SkillExtractionPluginTest.kt
git commit -m "feat: add SkillExtractionPlugin for real-time post-task skill capture"
```

---

## Task 7: Wire everything in `Main.kt`

**Files:**
- Modify: `app/src/main/kotlin/com/assistant/Main.kt`

No new tests — `Main.kt` is integration wiring; covered by the module tests.

- [ ] **Step 1: Add `SkillTool` import and wire it in both paths**

In `Main.kt`, add the import after the existing tool imports:

```kotlin
import com.assistant.tools.skill.SkillTool
```

`SkillTool` needs its own `WorkspaceLoader` (each agent/path has its own workspace). Add it in **two places**:

**Multi-agent path — inside `buildAgentEngine()`** (around line 72), update the tools list:

```kotlin
val tools = buildList {
    addAll(if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools)
    add(SkillTool(workspace))
}
val registry = ToolRegistry(tools)
```

**Legacy path** (around line 147), update the tools list:

```kotlin
val tools: List<ToolPort> = buildList {
    addAll(if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools)
    add(metricsTool)
    add(SkillTool(workspace))
}
```

- [ ] **Step 2: Pass `consolidationLlm` to `WorkspaceLoader` in legacy path and `buildAgentEngine`**

In `buildAgentEngine()`, update the `WorkspaceLoader` construction (around line 74):

```kotlin
val workspace = WorkspaceLoader(agentDir, fallbackDir = globalDir, consolidationLlm = llm)
```

In the legacy path (around line 152), update:

```kotlin
val workspace = WorkspaceLoader(globalDir, consolidationLlm = llm)
```

Also update the standalone `workspace` created for heartbeat/reflection at around line 234:

```kotlin
val workspace = WorkspaceLoader(globalDir, consolidationLlm = llm)
```

- [ ] **Step 3: Add `SkillExtractionPlugin` to the plugins list**

Add the import:

```kotlin
import com.assistant.agent.SkillExtractionPlugin
```

In `buildAgentEngine()`, update the function signature and pass the scope:

```kotlin
fun buildAgentEngine(
    agentName: String,
    config: AppConfig,
    llm: LangChain4jProvider,
    baseTools: List<ToolPort>,
    embeddingPort: LangChain4jEmbeddingProvider?,
    globalDir: File,
    appScope: CoroutineScope,
    plugins: List<EnginePlugin> = emptyList()
): AgentStack {
```

Inside `buildAgentEngine`, after the workspace and before the engine:

```kotlin
val extractionPlugin = SkillExtractionPlugin(llm, memory, workspace, appScope)
val allPlugins = plugins + extractionPlugin
val engine = AgentEngine(llm, memory, registry, assembler, compactionService = compaction, tokenTracker = tracker, plugins = allPlugins)
return AgentStack(engine, memory, tracker, tools, workspace, compaction, allPlugins)
```

In `main()`, create a shared `appScope` near the top of `main()` (after `globalDir`):

```kotlin
val appScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
```

Update all calls to `buildAgentEngine` to pass `appScope`:

```kotlin
// Multi-agent path (around line 163):
val baseStacks = allAgentNames.associateWith { buildAgentEngine(it, config, llm, baseTools, embeddingPort, globalDir, appScope, defaultPlugins) }
```

For the legacy path, add `SkillExtractionPlugin` directly to the plugins list (around line 146):

```kotlin
val extractionPlugin = SkillExtractionPlugin(llm, memory, workspace, appScope)
val plugins: List<EnginePlugin> = listOf(LoggingPlugin(), feedbackPlugin, extractionPlugin)
```

- [ ] **Step 4: Build the fat JAR to verify it compiles**

```bash
./gradlew shadowJar 2>&1 | tail -20
```

Expected: `BUILD SUCCESSFUL`, `app/build/libs/assistant.jar` created.

- [ ] **Step 5: Run all tests**

```bash
./gradlew test 2>&1 | tail -30
```

Expected: all tests pass across all modules.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/kotlin/com/assistant/Main.kt
git commit -m "feat: wire SkillTool, SkillExtractionPlugin, and consolidation into Main"
```

---

## Task 8: Open PR

- [ ] **Step 1: Push the branch**

```bash
git push -u origin feature/hermes-improvements
```

- [ ] **Step 2: Create PR**

```bash
gh pr create \
  --title "feat: Hermes-inspired improvements — frozen cache, skill system, consolidation, extraction" \
  --body "$(cat <<'EOF'
## Summary
- **A1** Frozen session prompt cache in `ContextAssembler` — workspace files loaded once per session instead of every LLM call
- **A2** Bounded USER.md and Soul.md with LLM consolidation when content exceeds 2000 chars
- **A3** Hybrid skill system — prose `.md` skills + executable `.sh`/`.py` skills via new `SkillTool`; system prompt now shows compact manifest instead of full bodies
- **B**  `SkillExtractionPlugin` captures reusable skills in real time after tool-using responses

## Test plan
- [ ] All module tests pass (`./gradlew test`)
- [ ] Fat JAR builds (`./gradlew shadowJar`)
- [ ] Send a message via WebChat, verify workspace files are not re-read on follow-up messages (check logs)
- [ ] Add a `.sh` skill to `~/.assistant/skills/`, ask agent to run it via `skill_run`
- [ ] Pad USER.md over 2000 chars, send a message, verify consolidation fires
EOF
)"
```
