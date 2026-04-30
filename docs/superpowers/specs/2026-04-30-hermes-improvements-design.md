# Hermes-Inspired Improvements — Design Spec

**Date:** 2026-04-30
**Scope:** A+B features from Hermes Agent research
**Modules touched:** `core`, `tools`, `app` (wiring only)

---

## Overview

Four self-contained improvements inspired by the Hermes Agent architecture. Each can be shipped and tested independently. No new Gradle modules, no new interfaces in `Ports.kt`.

| Feature | Files changed | New files |
|---|---|---|
| A1: Frozen system prompt cache | `ContextAssembler.kt` | — |
| A2: Bounded USER.md + Soul.md consolidation | `WorkspaceLoader.kt` | — |
| A3: Hybrid skill system | `WorkspaceLoader.kt`, `ContextAssembler.kt` | `tools/SkillTool.kt` |
| B: Per-task skill extraction plugin | `Main.kt` (wiring) | `core/SkillExtractionPlugin.kt` |

---

## A1 — Frozen System Prompt Cache

### Problem
`ContextAssembler.build()` reloads all workspace files (`bootstrap`, `identity`, `soul`, `user.md`, skills, facts, agent profiles) on every single LLM call within a session. This prevents LLM prefix caching (Anthropic and OpenAI both cache identical prompt prefixes), wasting tokens and adding latency.

### Design
`ContextAssembler` gets a `private val frozenPrompts = ConcurrentHashMap<String, String>()` keyed by `sessionId`.

On each `build(session, message)` call:
- **Cache hit** (`sessionId` in map): skip all `workspace.load*` and `memory.facts()` calls, reuse the frozen string.
- **Cache miss**: load all workspace data as today, build the prompt string, store it under `sessionId`, then return.

**What is frozen** (stable across a session): bootstrap, identity, soul, user.md, skills manifest, facts, agent profiles.

**What is never frozen** (per-message): `memory.history()`, `memory.search()`, the current user message. These are appended after the frozen prefix on every call.

**Cache lifecycle:** In-process only. A JVM restart clears it naturally. No explicit TTL or invalidation needed — sessions are short-lived and hot-reload restarts the process anyway.

**Facts written mid-session** (via `memory.saveFact()`) persist to disk immediately but only appear in the *next* session's frozen prompt. This is intentional — it preserves prefix stability.

### Interface impact
`ContextAssembler` signature is unchanged. No callers need to be updated.

---

## A2 — Bounded USER.md and Soul.md with LLM Consolidation

### Problem
`USER.md` and `Soul.md` are append-only today. Over time they bloat, injecting more and more tokens into every session with diminishing signal per token.

### Design
`WorkspaceLoader` gains an optional constructor parameter:
```kotlin
class WorkspaceLoader(
    val workspaceDir: File = ...,
    private val fallbackDir: File? = null,
    private val consolidationLlm: LlmPort? = null   // new
)
```

A private suspend method `consolidateIfNeeded(file: File, maxChars: Int = 2000)` is called at the end of `setUserField()` and `appendToSoul()`:

1. Read the file — if `length < maxChars`, return immediately (no-op in the common case).
2. Call `consolidationLlm.complete()` with the prompt:
   > *"The following file has grown too large. Consolidate it: merge related entries, remove duplicates, keep only high-signal facts. Output only the raw consolidated content, no commentary."*
3. Write the LLM response back to the file.

**Mutex safety:** `consolidateIfNeeded` must be called while holding `writeMutex` (read-then-write would race otherwise). `appendToSoul` already holds the mutex — the call goes inside the existing lock. `setUserField` does not currently hold a mutex and must acquire it before calling `consolidateIfNeeded`.

**Default (`consolidationLlm = null`):** behaviour is identical to today — no LLM call, no cap enforced. Existing tests are unaffected.

**`maxChars`:** 2000 chars (~400–500 tokens) for USER.md; same default for Soul.md. Configurable at call site.

**`LlmPort` in `WorkspaceLoader`:** The dependency is held as a nullable field and only invoked when the cap is exceeded. `WorkspaceLoader` lives in `core/` which already depends on `LlmPort`, so no new module dependency is introduced.

---

## A3 — Hybrid Skill System

### Problem
Skills today are markdown prose — the LLM reads the procedure and translates it into tool calls. This adds an unnecessary interpretation layer for deterministic automations that should just run directly.

### Design

Two skill types, discovered by file extension in `~/.assistant/skills/`:

| Type | Extension | Execution |
|---|---|---|
| Prose | `.md` | LLM reads and follows the procedure via tool calls |
| Executable | `.sh`, `.py` | Script executed directly by `SkillTool`; no LLM interpretation |

#### Skill metadata

**Prose skills** (`.md`): YAML frontmatter as today — `name`, `description`, `enabled`, `triggers`.

**Executable skills** (`.sh`, `.py`): metadata in comment header at the top of the file:
```bash
#!/usr/bin/env bash
# name: Deploy to prod
# description: Builds the fat JAR and rsyncs it to the server
# triggers: deploy, ship to prod
```

#### WorkspaceLoader changes

New data class:
```kotlin
data class SkillManifestEntry(
    val name: String,
    val description: String,
    val type: SkillType,   // PROSE | EXECUTABLE
    val fileName: String
)
enum class SkillType { PROSE, EXECUTABLE }
```

New method `loadSkillManifest(): List<SkillManifestEntry>` — reads frontmatter/headers only, no body loaded. Scans both `.md` and `.sh`/`.py` files.

Existing `loadSkills(): List<SkillEntry>` is unchanged (used by `ReflectionService` which needs full bodies).

#### ContextAssembler changes

Switches from `loadSkills()` to `loadSkillManifest()` in the frozen section. System prompt now shows a compact list:
```
## Skills
- Deploy to prod [executable]: Builds the fat JAR and rsyncs it to the server
- Triage inbox [prose]: Process and prioritize email inbox
```
instead of full markdown bodies.

#### SkillTool (new, `tools/SkillTool.kt`)

Implements `ToolPort` with three commands:

**`skill_list`** — returns the full manifest as a formatted string. Useful mid-conversation if the agent wants to re-browse.

**`skill_view(skill_name: String)`** — returns the prose body for `.md` skills; returns the script source for executable skills (so the agent can inspect before running if needed). Returns `Observation.Error` for unknown skill names.

**`skill_run(skill_name: String, env: String?)`** — executable skills only. `CommandSpec` params: `skill_name` (string, required) + `env` (string, optional — a JSON object of environment variable key-value pairs, e.g. `{"TARGET":"prod","VERSION":"1.2"}`):
1. Resolves `skill_name` to a file inside `~/.assistant/skills/`. Rejects any name containing `..` or `/` — returns `Observation.Error` without executing.
2. Verifies the file is `.sh` or `.py` (not a prose skill).
3. Parses `env` JSON (if provided) into a `Map<String, String>`. Passes entries to `ProcessBuilder.environment()` — never string-interpolated into the command.
4. Launches via `ProcessBuilder` with a configurable timeout (default 120s).
5. Returns combined stdout + stderr as `Observation.Success`, or `Observation.Error` on non-zero exit / timeout.

Returns `Observation.Error` if called on a prose skill.

---

## B — SkillExtractionPlugin

### Problem
`ReflectionService` can extract one skill per nightly cycle, based on a broad look at recent sessions. High-signal moments — when the agent just solved something novel mid-conversation — are missed until the next morning.

### Design

New `SkillExtractionPlugin : EnginePlugin` in `core/`:

```kotlin
class SkillExtractionPlugin(
    private val llm: LlmPort,
    private val memory: MemoryPort,
    private val workspace: WorkspaceLoader,
    private val scope: CoroutineScope
)
```

**Fires on** `onResponse(session, text, steps)` — only when `steps > 1` (tools were used). Because `fireOnResponse` is called after `memory.append` and after the streaming response is complete, this never adds latency visible to the user.

**Extraction flow** (runs in `scope.launch` — fully background):
1. Load last 6 messages from `memory.history(session.id, 6)` for context.
2. Load existing skill names from `workspace.loadSkillManifest()` to avoid duplicates.
3. Call `llm.complete()` with prompt:
   > *"Here is a recent assistant conversation. The assistant used tools to complete a task. Was this a novel, non-trivial approach not already covered by the skills listed below? If yes, extract a reusable skill: output `name:`, `description:`, `triggers:`, `body:`. If no, output exactly: NO_SKILL."*
4. Parse response:
   - `NO_SKILL` → done, no writes.
   - Valid skill draft → call `workspace.saveSkill()`.
5. Errors are caught and logged as warnings — extraction failure never affects the user.

**Uses `llm.complete()`** (not streaming, no function calls needed — just text classification + extraction).

**`scope`** is the application `CoroutineScope` from `Main.kt`, the same one already used for heartbeat and reflection scheduling.

**Coexistence with `ReflectionService`:** The nightly reflection still runs and can also produce skills. `SkillExtractionPlugin` handles the high-signal real-time case; reflection handles the broader pattern detection. Both call `workspace.saveSkill()` which is idempotent for the same filename.

---

## Wiring in Main.kt

1. Construct `WorkspaceLoader` with `consolidationLlm = llm` (where `llm` is the `LangChain4jProvider`).
2. Construct `SkillTool(workspaceLoader)` and add to the tools list.
3. Construct `SkillExtractionPlugin(llm, memory, workspaceLoader, applicationScope)` and add to the plugins list passed to `AgentEngine`.
4. No config changes needed — consolidation and extraction are always-on once wired. (Could add `enabled` flags later if needed.)

---

## Testing

### A1 — Frozen cache (`ContextAssemblerTest`)
- Call `build()` twice with same `sessionId` → `workspace.loadSoul()` (and all other load methods) called exactly once (mockk `verify(exactly = 1)`).
- Call `build()` with two different `sessionId`s → each triggers a fresh load.

### A2 — Consolidation (`WorkspaceLoaderTest`)
- USER.md over 2000 chars + `setUserField()` → LLM mock called with consolidation prompt, result written back.
- USER.md under cap → no LLM call.
- Same two cases for Soul.md via `appendToSoul()`.
- `consolidationLlm = null` (default) → no LLM call regardless of file size.

### A3 — Hybrid skills
**`WorkspaceLoaderTest`:**
- `loadSkillManifest()` returns `PROSE` entries for `.md` files and `EXECUTABLE` entries for `.sh` files, with no body.
- Disabled skills (`enabled: false`) are excluded from manifest.

**`SkillToolTest`** (new, `tools/`):
- `skill_list` returns both prose and executable entries.
- `skill_view` returns prose body for `.md`, script source for `.sh`.
- `skill_view` on unknown name → `Observation.Error`.
- `skill_run` on a real temp `.sh` script → stdout captured as `Observation.Success`.
- `skill_run` with path traversal arg (`../etc/passwd`) → `Observation.Error`, no execution.
- `skill_run` on a prose skill → `Observation.Error`.

### B — Extraction plugin (`SkillExtractionPluginTest`)
- `steps == 1` → LLM never called.
- `steps > 1`, LLM returns `NO_SKILL` → `workspace.saveSkill()` never called.
- `steps > 1`, LLM returns valid draft → `workspace.saveSkill()` called with correct fields.
- LLM throws exception → no crash, warning logged, `saveSkill()` not called.
- Uses `TestScope` from `kotlinx-coroutines-test`.
