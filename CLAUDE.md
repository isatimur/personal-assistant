# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Run Commands

```bash
# Build fat JAR
./gradlew shadowJar

# Run the assistant
java -jar app/build/libs/assistant.jar

# Run all tests
./gradlew test

# Run tests for a specific module
./gradlew :core:test
./gradlew :channels:test
./gradlew :tools:test
./gradlew :providers:test
./gradlew :memory:test

# Run a single test class
./gradlew :core:test --tests "com.assistant.domain.AgentEngineTest"

# Run a single test method
./gradlew :core:test --tests "com.assistant.domain.AgentEngineTest.someMethod"

# Build without tests
./gradlew build -x test
```

The WebChat UI is a React + TypeScript app in `channels/webchat-ui/`. It is built automatically by the `channels` Gradle module's `processResources` task (which runs `npm install` then `npm run build`). You only need to run npm commands manually if you're iterating on the UI alone.

## Module Architecture

Six Gradle modules with clear separation:

- **`app`** — Entry point (`Main.kt`), config loading, `PluginLoader`, wires all modules together
- **`core`** — Domain logic: `AgentEngine`, ports/interfaces, `ContextAssembler`, `CompactionService`, `TokenTracker`, `ToolRegistry`, gRPC stubs (generated from `agent.proto`)
- **`channels`** — Channel adapters: Telegram (voice, image, commands, reminders), Discord, Slack (Socket Mode), WebChat (Ktor WebSocket + React UI), WhatsApp (Meta Cloud API)
- **`providers`** — LangChain4j LLM providers (OpenAI, Anthropic, Ollama) + `OpenAiTtsProvider` + `LangChain4jEmbeddingProvider`
- **`tools`** — Tool implementations: Shell, Web (Playwright), FileSystem, Email, GitHub, Jira, Linear, Http, KnowledgeIngest, AskAgent, MCP loader
- **`memory`** — SQLite-backed memory with FTS5 full-text search and optional embedding vectors
- **`examples/`** — Reference plugin templates (sysinfo, calculator, weather tools)

## Key Architectural Patterns

### Ports/Adapters
All cross-module communication goes through interfaces in `core/src/main/kotlin/com/assistant/ports/Ports.kt`:
- `LlmPort` — LLM completion with and without function calling; `stream()` for token-by-token delivery
- `TtsPort` — Text-to-speech synthesis returning MP3 bytes
- `ToolPort` — Tool registry entries (`name`, `description`, `commands()`, `execute()`)
- `MemoryPort` — Conversation history, facts, semantic search
- `EmbeddingPort` — Optional vector embeddings
- `EnginePlugin` — Lifecycle hooks into the agent loop (see below)

### Agent Loop
`AgentEngine.kt` runs up to 10 steps: Think → Act (tool call) → Observe → repeat → Respond. The loop terminates when LLM returns text instead of a function call. The final synthesis step uses `LlmPort.stream()`, forwarding tokens to the channel via `onProgress` prefixed with `STREAM_TOKEN_PREFIX` (``). Tool-call steps remain non-streaming.

The engine uses `completeWithFunctionsFast()` for tool-selection steps (may use a faster model) and `stream()` only for the final synthesis.

### EnginePlugin Hooks
`EnginePlugin` (in `Ports.kt`) provides optional callbacks fired at every stage:
`onInput` → `beforeLlm` / `afterLlm` → `beforeTool` / `afterTool` → `onResponse` / `onError`.
All methods have default no-op implementations. `TokenTracker` and `FeedbackStore` are implemented as `EnginePlugin`s.

### Config System
Two-tier YAML loading via KAML + kotlinx-serialization:
1. `config/application.yml` — base config
2. `config/secrets.yml` — API keys overlay (not in git)

`ConfigWatcher` monitors both files with a 5-second debounce and triggers JVM exit on change (process manager handles restart).

### Workspace Personalization
At startup, `ContextAssembler` loads behavioral files in parallel from `~/.assistant/`:
- `bootstrap.md`, `identity.md`, `soul.md`, `user.md`, `skills.md` → system prompt
- `agent-profiles.yaml` → multi-agent routing rules

For multi-agent mode each agent reads its own workspace at `~/.assistant/agents/<name>/`, with `~/.assistant/` as fallback.

### Multi-Agent Routing
When `routing:` is configured in `application.yml`, `Main.kt` builds one `AgentStack` per named agent (each with its own `SqliteMemoryStore`, `ContextAssembler`, and `CompactionService`). Incoming messages are routed by channel (e.g., `telegram: personal`, `discord: work-agent`).

Agents communicate via `AgentBus`:
- **In-process `LocalAgentBus`** — all agents in the same JVM share the bus; `AskAgentTool` routes calls through it.
- **gRPC `GrpcAgentBus`** — distributed agents across processes; each process exposes `AgentGrpcServer` on a configurable port. Remote addresses are resolved via static config or a filesystem `ServiceRegistry`.

### Plugin System
`PluginLoader` (in `app/`) uses Java `ServiceLoader` with a custom `URLClassLoader` pointing at JARs in `~/.assistant/plugins/`. It discovers implementations of `ToolPort`, `ChannelPort`, `LlmPort`, `MemoryPort`, and `EmbeddingPort`. See `examples/sysinfo-tool-plugin/` for a minimal working example.

### MCP Integration
`McpServerLoader` (in `tools/`) reads server definitions from `~/.assistant/mcp/` and wraps each MCP tool as a `ToolPort` via `McpToolPort`. Loaded servers are appended to the tool list before `ToolRegistry` is built.

### Reflection Loop
A nightly cron job (configurable via `reflection:` in `application.yml`) reads recent conversation history, asks the LLM to reflect, and updates `soul.md`, `skills.md`, and `user.md` in the workspace. Controlled by `update-soul`, `update-skills`, `update-user`, and `dry-run` flags.

### Runtime Data
All runtime state lives in `~/.assistant/`:
- `memory.db` — SQLite database (single-agent path)
- `agents/<name>/memory.db` — per-agent databases (multi-agent path)
- `reminders.json` — scheduled reminders
- `last-chat-id` — heartbeat target
- `plugins/` — drop-in JARs for ToolPort / ChannelPort extensions
- `mcp/` — MCP server definitions

## Critical Quirks

**OpenAI model `gpt-5-nano-2025-08-07`**: Must set `temperature(1.0)` explicitly in `LangChain4jProvider.kt`. The model rejects any other temperature value with HTTP 400. LangChain4j defaults to 0.7, which breaks this model.

**Config hot-reload**: Changing `config/application.yml` or `config/secrets.yml` causes the JVM to exit — the process manager (e.g., `launchd`, `systemd`) must be configured to restart it.

**SQLite thread safety**: `SqliteMemoryStore` uses `Mutex` locks — never bypass them when modifying the DB layer. In-memory SQLite (`:memory:` path, used in tests) requires a single shared JDBC connection; do not open multiple connections.

**gRPC proto generation**: `core` generates gRPC stubs from `core/src/main/proto/agent.proto` via the `protobuf` Gradle plugin. After editing `.proto` files, run `./gradlew :core:generateProto` before building.

## Testing Patterns

- JUnit 5 + Mockk throughout; coroutine tests use `runTest`
- Mock tools via `ToolPort` interface — no real API calls in unit tests
- Agent engine tests wire mock `LlmPort`, `MemoryPort`, and `ToolPort` directly
- Config tests parse YAML strings to validate deserialization
- `SqliteMemoryStore(":memory:", null)` gives an isolated in-memory DB for memory tests

## Adding a New Tool

1. Create class in `tools/` implementing `ToolPort`
2. Add a config data class in `app/src/main/kotlin/com/assistant/Config.kt` if needed
3. Register in `Main.kt` where the tool list is assembled
4. Add config section to `config/application.yml` with `enabled: false` as default

Tool command names must be globally unique across all registered tools because `ToolRegistry` dispatches by exact command name match.

## Adding a New Channel

1. Create adapter in `channels/` implementing `ChannelPort` (and `Closeable` if it owns a server)
2. Add `Channel.YOUR_CHANNEL` to the enum in `core/src/main/kotlin/com/assistant/domain/Types.kt`
3. Add a config data class + secrets class in `Config.kt`; wire secrets in `loadConfig()`
4. Instantiate and call `start()` in `Main.kt` guarded by `config.yourChannel.enabled`
5. Add disabled-by-default stanza to `config/application.yml`

**Streaming convention**: channels detect `STREAM_TOKEN_PREFIX` (``) in the `onProgress` callback to identify LLM tokens vs. tool-use progress messages. Use `outgoing.trySend()` / non-blocking calls from inside the `(String) -> Unit` lambda; reserve suspend calls for the surrounding coroutine body.

**TTS**: `TtsPort` is wired into `TelegramAdapter` only. Pass `ttsPort` from `Main.kt` when constructing the adapter.
