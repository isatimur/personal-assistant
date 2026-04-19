# Phase 1 — Runtime Reliability Design

**Date:** 2026-04-12  
**Status:** Approved

## Summary

Five targeted improvements to harden the personal-assistant at runtime: split the 395-line `Main.kt` into focused builder files, add coroutine-level tool timeouts, add a standalone health-check HTTP server, add backpressure at the Gateway and WebChat layers, and add MCP subprocess crash recovery with exponential-backoff retry and a circuit breaker.

---

## Feature 1 — Main.kt Refactor

**Goal:** Reduce `Main.kt` from ~395 lines to ~80 lines of pure wiring by extracting three builder files.

**Files created:**
- `app/src/main/kotlin/com/assistant/Wiring.kt` — `buildTools(config, mcpServers): List<ToolPort>` and `buildAgentEngine(config, tools, dbPath): AgentEngine`
- `app/src/main/kotlin/com/assistant/Scheduling.kt` — `startHeartbeat(config, engine, scope)` and `startReflection(config, engine, scope)`
- `app/src/main/kotlin/com/assistant/Channels.kt` — `buildChannels(config, engineFn): List<Closeable>` and `startAll(channels)`

**Files modified:**
- `app/src/main/kotlin/com/assistant/Main.kt` — reduced to: load config → call builders → `Runtime.getRuntime().addShutdownHook` → block

No behavior changes. No new config. All existing tests continue to compile and pass.

---

## Feature 2 — Tool Timeouts

**Goal:** Prevent a hung HTTP/GitHub/Jira/Linear tool call from blocking the agent loop forever.

**Files modified:**
- `app/src/main/kotlin/com/assistant/Config.kt` — add `@SerialName("tool-timeout-ms") val toolTimeoutMs: Long = 30_000` to `ToolsConfig`
- `config/application.yml` — add `tools.tool-timeout-ms: 30000` (documented, can be overridden)
- `core/src/main/kotlin/com/assistant/agent/AgentEngine.kt` — wrap `tool.execute(cmd, args)` in `withTimeout(toolTimeoutMs) { ... }`. On `TimeoutCancellationException` return `Observation.Error("Tool '${cmd}' timed out after ${toolTimeoutMs}ms")` and continue the loop.

**Interaction with ShellTool:** `ShellTool` has its own process-level timeout (`timeout-seconds`). The new coroutine timeout is a safety net layered on top — if the shell timeout fires first, `ShellTool` returns normally before the coroutine timeout hits. If `ShellTool` somehow hangs past its own timeout, the coroutine timeout kills the coroutine.

**Default:** 30 seconds per tool call (not per agent turn).

---

## Feature 3 — Health Check Endpoint

**Goal:** Provide a lightweight, always-on HTTP endpoint for container health probes and monitoring, independent of WebChat.

**Files created:**
- `app/src/main/kotlin/com/assistant/HealthServer.kt` — starts a Ktor Netty server. Constructor takes `port: Int` and `isReady: () -> Boolean`.

**Config added to `Config.kt`:**
```kotlin
@Serializable data class HealthConfig(
    val enabled: Boolean = true,
    val port: Int = 9090
)
```
Added to `AppConfig` as `val health: HealthConfig = HealthConfig()`.

**Endpoints:**
- `GET /health` → `200 {"status":"ok","uptime_seconds":N}` — combined liveness + readiness
- `GET /health/live` → `200 OK` — always (liveness probe)
- `GET /health/ready` → `200 OK` once `isReady()` returns true, `503 {"status":"starting"}` before that

**Lifecycle:** `HealthServer` starts before channels (so readiness probe returns 503 during startup), sets ready after all channels have called `start()`. Stopped in shutdown hook.

**application.yml addition:**
```yaml
health:
  enabled: true
  port: 9090
```

---

## Feature 4 — Backpressure

**Goal:** Prevent unbounded memory growth when message load exceeds processing capacity.

### 4a — Gateway concurrency limit

**Files modified:**
- `app/src/main/kotlin/com/assistant/Config.kt` — add `@SerialName("max-concurrent") val maxConcurrent: Int = 4` to `RoutingConfig`
- `core/src/main/kotlin/com/assistant/agent/Gateway.kt` — add `private val semaphore = kotlinx.coroutines.sync.Semaphore(maxConcurrent)`. In `handle()` (which is already a suspend function):

```kotlin
val acquired = withTimeoutOrNull(5_000) { semaphore.acquire() } != null
if (!acquired) {
    onProgress("I'm currently handling too many requests. Please try again in a moment.")
    return
}
try {
    engine.process(...)
} finally {
    semaphore.release()
}
```

Default: 4 concurrent requests across all sessions for a given agent.

### 4b — WebChat per-session message queue

**Files modified:**
- `channels/src/main/kotlin/com/assistant/webchat/WebChatAdapter.kt` — replace unbounded `scope.launch { handle(msg) }` with a per-session `Channel<WsMessage>(capacity = 100)`. A single consumer coroutine per session drains the channel. If the channel is full on `trySend()`, respond immediately with `{"error":"rate_limited"}` and drop the message.

---

## Feature 5 — MCP Crash Recovery

**Goal:** Automatically restart a crashed MCP subprocess rather than leaving it permanently broken.

**Files modified:**
- `tools/src/main/kotlin/com/assistant/mcp/McpToolPort.kt`

**Design:**

```
State machine per McpToolPort instance:
  RUNNING → (subprocess dies) → RESTARTING → (success) → RUNNING
                                            → (3 failures) → DEAD (60s cooldown) → RESTARTING
```

**Changes to `McpToolPort`:**
1. Store reference to `Process` by wrapping `ProcessBuilder` launch directly in `McpToolPort` instead of delegating process creation entirely to `StdioClientTransport`. `McpToolPort` launches the subprocess via `ProcessBuilder(command).start()`, passes the streams to `StdioClientTransport(process.inputStream, process.outputStream)`, and holds `private var process: Process`.
2. `isAlive(): Boolean` — checks `process.isAlive`.
3. `restart(): Boolean` — rebuilds `McpClient` and `StdioClientTransport`, relaunches subprocess, re-fetches tool list. Returns true on success.
4. Wrap `callTool()` — if exception thrown AND `!isAlive()`, call `attemptRestart()` before returning error.
5. `attemptRestart()` — tries `restart()` up to 3 times with 1s/2s/4s delays (`kotlinx.coroutines.delay`). On all failures, sets `deadUntil = now + 60s`. During cooldown, `callTool()` returns `Observation.Error` immediately without retrying.
6. `commands()` — returns cached tool list during cooldown (tools visible, calls fail with clear message).

**No new config.** Retry counts and cooldown are constants (not exposed as config — YAGNI).

---

## Files Changed

| File | Change |
|---|---|
| `app/.../Main.kt` | Reduced to ~80 lines of wiring |
| `app/.../Wiring.kt` | New — tool + engine builder functions |
| `app/.../Scheduling.kt` | New — heartbeat + reflection startup |
| `app/.../Channels.kt` | New — channel builder + start functions |
| `app/.../HealthServer.kt` | New — Ktor health endpoint |
| `app/.../Config.kt` | Add `HealthConfig`, `toolTimeoutMs`, `maxConcurrent` |
| `config/application.yml` | Document new `health.*` and `tool-timeout-ms` |
| `core/.../AgentEngine.kt` | Wrap tool execution in `withTimeout()` |
| `core/.../Gateway.kt` | Add `Semaphore` concurrency limit |
| `channels/.../WebChatAdapter.kt` | Per-session `Channel` queue, drop on full |
| `tools/.../McpToolPort.kt` | Crash detection, restart with backoff, circuit breaker |

## Not Changed

- All existing channel adapters (Telegram, Discord, Slack, WhatsApp) — unaffected
- `CompactionService`, `ContextAssembler`, `TokenTracker` — unaffected
- `SqliteMemoryStore` — unaffected
- Test modules — all 336 tests continue to pass; new tests added per feature
