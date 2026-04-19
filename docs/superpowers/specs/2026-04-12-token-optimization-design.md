# Token Cost Optimization Design

**Date:** 2026-04-12  
**Status:** Approved

## Summary

Four targeted optimizations to cut LLM API cost, ordered by ROI. All changes are backward-compatible and provider-agnostic where possible.

---

## Optimization 1 — Anthropic Prompt Caching

**File:** `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt`

In the `"anthropic"` branch of `buildModel()` and `buildStreamingModel()`, add `.cacheType("ephemeral")` to the builder. This tells Anthropic to cache the system prompt after the first request in a session; subsequent reads cost ~10% of normal input price.

- Only applied in the `"anthropic"` branch — OpenAI caches automatically for inputs >1024 tokens (no code change needed), Ollama is local/free.
- No behavior change; no new config knobs.
- Cache TTL is 5 minutes of inactivity (Anthropic's "ephemeral" tier).

**Expected savings:** 70–80% on repeated-turn system prompt cost.

---

## Optimization 2 — Fast Model for CompactionService

**Files:** `core/src/main/kotlin/com/assistant/ports/Ports.kt`, `core/src/main/kotlin/com/assistant/agent/CompactionService.kt`, `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt`

`CompactionService` currently calls `llm.complete()` (Sonnet) for conversation summarization. Summarization is a simple, mechanical task — Haiku is more than capable at 10× lower cost.

**Changes:**
1. Add `suspend fun completeFast(messages: List<ChatMessage>): String` to `LlmPort`. Default implementation (for providers without a fast model) delegates to `complete()`.
2. `LangChain4jProvider` implements `completeFast()` to use `fastLlm ?: model`.
3. `CompactionService` switches `llm.complete(prompt)` → `llm.completeFast(prompt)`.

No config changes required — `fast-model` is already in `application.yml`.

---

## Optimization 3 — Workspace File Cache in ContextAssembler

**File:** `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt`

`build()` currently reads soul.md, user.md, bootstrap.md, identity.md, skills, and agent-profiles from disk on **every message**. These files change rarely (only during reflection or manual edits).

**Change:** Add an internal `WorkspaceCache` — a simple `ConcurrentHashMap<String, Pair<Long, Any>>` storing `(timestampMs, value)`. Cache entries are valid for 5 minutes (configurable via constructor param `cacheMaxAgeMs = 300_000L`). Each workspace loader method (`loadSoul`, `loadUser`, etc.) is wrapped with a cache-aside check before calling the real `WorkspaceLoader`.

- Cache is per-`ContextAssembler` instance (one per agent in multi-agent mode — correct).
- On JVM restart, cache is cold — files are re-read once.
- TTL is intentionally short so reflection updates propagate within 5 minutes.

---

## Optimization 4 — Fallback Provider on Rate Limit

**Files:** `app/src/main/kotlin/com/assistant/Config.kt`, `providers/src/main/kotlin/com/assistant/llm/ModelConfig.kt`, `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt`, `config/application.yml`

When Anthropic (or any provider) rate-limits, all in-flight requests fail. A fallback provider lets the agent continue on a cheaper/different model until the rate limit clears.

**Changes:**
1. Add `fallback-provider: ""` and `fallback-model: ""` to `LlmConfig` (Config.kt) and `ModelConfig`.
2. `LangChain4jProvider` builds an optional `fallbackModel: ChatLanguageModel?` and `fallbackStreamingModel: StreamingChatLanguageModel?` from those fields.
3. In `completeWithModel()` and `stream()`, wrap the primary call in a try/catch. On a rate-limit exception (detect by message containing "rate" or status 429, or `RateLimitException` if LangChain4j exposes it), retry once with the fallback model. Log which model was used.
4. If no fallback is configured, the exception propagates as before (no behavior change for existing users).

**Config example (application.yml):**
```yaml
llm:
  provider: anthropic
  model: claude-sonnet-4-6
  fast-model: claude-haiku-4-5-20251001
  fallback-provider: ollama          # optional
  fallback-model: llama3.2           # optional
```

---

## Heartbeat — No Change

The heartbeat fires a real user-facing morning briefing. Tool-selection steps already use Haiku (`fast-model`). Sonnet handles synthesis — appropriate for a meaningful user-facing message. No change.

---

## Files Changed

| File | Change |
|---|---|
| `providers/.../LangChain4jProvider.kt` | Anthropic caching, `completeFast()`, fallback retry |
| `providers/.../ModelConfig.kt` | Add `fallbackProvider`, `fallbackModel` fields |
| `app/.../Config.kt` | Add `fallback-provider`, `fallback-model` to `LlmConfig` |
| `core/.../Ports.kt` | Add `completeFast()` to `LlmPort` |
| `core/.../CompactionService.kt` | Switch to `completeFast()` |
| `core/.../ContextAssembler.kt` | Add workspace file TTL cache |
| `config/application.yml` | Document new optional `fallback-*` fields |

## Not Changed

- `HeartbeatRunner` — already optimal
- `AgentEngine` — no changes needed
- `Main.kt` — no new wiring required
- All channel adapters — unaffected
