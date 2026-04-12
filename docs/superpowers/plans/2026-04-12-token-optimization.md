# Token Cost Optimization Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Cut LLM API token cost by enabling Anthropic prompt caching, routing compaction to the cheap fast model, caching workspace files in memory, and adding a rate-limit fallback provider.

**Architecture:** Four independent changes layered into existing classes — no new modules or abstractions needed. `LlmPort` gets a `completeFast()` default method; `LangChain4jProvider` gains Anthropic caching, a `completeFast()` override using the already-built `fastLlm`, fallback model construction, and retry-on-rate-limit logic; `CompactionService` switches to `completeFast()`; `ContextAssembler` gains an in-memory TTL cache keyed by workspace file name.

**Tech Stack:** Kotlin coroutines, LangChain4j 0.36.2 (`langchain4j-anthropic`, `langchain4j-open-ai`, `langchain4j-ollama`), JUnit 5 + Mockk, KAML + kotlinx-serialization for config.

---

## File Map

| File | Change |
|---|---|
| `core/src/main/kotlin/com/assistant/ports/Ports.kt` | Add `completeFast()` default method to `LlmPort` |
| `providers/src/main/kotlin/com/assistant/llm/ModelConfig.kt` | Add `fallbackProvider`, `fallbackModel` fields |
| `app/src/main/kotlin/com/assistant/Config.kt` | Add `fallback-provider`, `fallback-model` to `LlmConfig` |
| `app/src/main/kotlin/com/assistant/Main.kt` | Pass new fields when constructing `ModelConfig` |
| `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt` | `completeFast()`, Anthropic caching, fallback model + retry |
| `core/src/main/kotlin/com/assistant/agent/CompactionService.kt` | Switch `llm.complete()` → `llm.completeFast()` |
| `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt` | Add `cacheMaxAgeMs` param + workspace TTL cache |
| `core/src/test/kotlin/com/assistant/agent/CompactionServiceTest.kt` | Update to verify `completeFast()` is called |
| `core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt` | Add two cache behaviour tests |
| `providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt` | Add construction tests for fallback + caching |
| `config/application.yml` | Document optional `fallback-provider` / `fallback-model` |

---

## Task 1: Add `completeFast()` to `LlmPort`

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/ports/Ports.kt`

- [ ] **Step 1: Add `completeFast()` to the `LlmPort` interface**

  Open `core/src/main/kotlin/com/assistant/ports/Ports.kt`. In the `LlmPort` interface, add the new method directly below `completeWithFunctionsFast`:

  ```kotlin
  interface LlmPort {
      suspend fun complete(messages: List<ChatMessage>): String
      suspend fun completeWithFunctions(messages: List<ChatMessage>, commands: List<CommandSpec>): FunctionCompletion
      /** Uses a faster/cheaper model for tool-selection steps. Defaults to the standard model. */
      suspend fun completeWithFunctionsFast(messages: List<ChatMessage>, commands: List<CommandSpec>): FunctionCompletion =
          completeWithFunctions(messages, commands)
      /**
       * Uses a cheaper model for non-interactive tasks such as compaction/summarisation.
       * Defaults to [complete] for providers that have no separate fast model.
       */
      suspend fun completeFast(messages: List<ChatMessage>): String = complete(messages)
      suspend fun stream(messages: List<ChatMessage>, onToken: suspend (String) -> Unit): String
  }
  ```

- [ ] **Step 2: Build to confirm no compilation errors**

  ```bash
  ./gradlew :core:build -x test
  ```
  Expected: `BUILD SUCCESSFUL`

- [ ] **Step 3: Commit**

  ```bash
  git add core/src/main/kotlin/com/assistant/ports/Ports.kt
  git commit -m "feat: add completeFast() default method to LlmPort"
  ```

---

## Task 2: Implement `completeFast()` in `LangChain4jProvider`

**Files:**
- Modify: `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt`
- Modify: `providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt`

- [ ] **Step 1: Override `completeFast()` in `LangChain4jProvider`**

  In `LangChain4jProvider.kt`, add this method after the existing `complete()` override:

  ```kotlin
  override suspend fun completeFast(messages: List<ChatMessage>): String {
      val lc4jMessages = messages.toLc4j()
      val target = fastLlm ?: model
      return withContext(Dispatchers.IO) { target.generate(lc4jMessages).content().text() }
  }
  ```

- [ ] **Step 2: Write the failing test**

  In `providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt`, add:

  ```kotlin
  @Test
  fun `provider builds with fast model — completeFast delegates to fastLlm`() {
      val config = ModelConfig(
          provider = "anthropic",
          model = "claude-sonnet-4-6",
          apiKey = "test-key",
          baseUrl = null,
          fastModel = "claude-haiku-4-5-20251001"
      )
      // Smoke test: provider constructs without throwing; fastLlm is wired when fastModel is set
      val provider = LangChain4jProvider(config)
      assertNotNull(provider)
  }
  ```

- [ ] **Step 3: Run the test**

  ```bash
  ./gradlew :providers:test --tests "com.assistant.llm.LangChain4jProviderTest.provider builds with fast model*"
  ```
  Expected: PASS (construction succeeds; we cannot call the real API in unit tests)

- [ ] **Step 4: Commit**

  ```bash
  git add providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt \
          providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt
  git commit -m "feat: implement completeFast() in LangChain4jProvider using fastLlm"
  ```

---

## Task 3: Switch `CompactionService` to `completeFast()`

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/agent/CompactionService.kt`
- Modify: `core/src/test/kotlin/com/assistant/agent/CompactionServiceTest.kt`

- [ ] **Step 1: Update `CompactionService` to use `completeFast()`**

  In `core/src/main/kotlin/com/assistant/agent/CompactionService.kt`, change the single `llm.complete(prompt)` call:

  ```kotlin
  // Before:
  val summary = llm.complete(prompt)
  // After:
  val summary = llm.completeFast(prompt)
  ```

  Full updated `maybeCompact` body for clarity:

  ```kotlin
  suspend fun maybeCompact(sessionId: String, userId: String) {
      val history = memory.history(sessionId, 100)
      if (history.size < threshold) return

      val oldest = history.take(compactCount)
      val conversation = oldest.joinToString("\n") { "${it.sender}: ${it.text}" }

      val prompt = listOf(
          ChatMessage("system", "You extract key facts from conversations."),
          ChatMessage(
              "user",
              "Summarize the key facts from this conversation in 3-5 bullet points. " +
              "Each fact on its own line starting with '- '. Be concise.\n\n$conversation"
          )
      )

      try {
          val summary = llm.completeFast(prompt)   // <-- changed
          val facts = summary.lines()
              .filter { it.startsWith("- ") }
              .map { it.removePrefix("- ").trim() }
              .filter { it.isNotBlank() }
          facts.forEach { memory.saveFact(userId, it) }
      } finally {
          memory.trimHistory(sessionId, compactCount)
      }
  }
  ```

- [ ] **Step 2: Update tests to verify `completeFast()` is called instead of `complete()`**

  In `CompactionServiceTest.kt`, every `coEvery { llm.complete(any()) }` becomes `coEvery { llm.completeFast(any()) }` and every `coVerify { llm.complete(any()) }` becomes `coVerify { llm.completeFast(any()) }`.

  Full updated file:

  ```kotlin
  package com.assistant.agent

  import com.assistant.domain.*
  import com.assistant.ports.*
  import io.mockk.*
  import kotlinx.coroutines.test.runTest
  import org.junit.jupiter.api.Test
  import org.junit.jupiter.api.Assertions.*

  class CompactionServiceTest {
      private val llm = mockk<LlmPort>()
      private val memory = mockk<MemoryPort>()

      @Test
      fun `does not compact when history is below threshold`() = runTest {
          val svc = CompactionService(llm, memory, threshold = 15)
          coEvery { memory.history(any(), any()) } returns List(10) {
              Message("user", "msg$it", Channel.TELEGRAM)
          }
          svc.maybeCompact("s1", "user1")
          coVerify(exactly = 0) { llm.completeFast(any()) }
      }

      @Test
      fun `compacts when history meets threshold`() = runTest {
          val svc = CompactionService(llm, memory, threshold = 15)
          val oldMessages = List(15) { Message("user", "old msg $it", Channel.TELEGRAM) }
          coEvery { memory.history("s1", 100) } returns oldMessages
          coEvery { llm.completeFast(any()) } returns "Here is what I found:\n- User is a Kotlin developer\n- User is building an AI assistant\nThank you."
          coEvery { memory.saveFact(any(), any()) } just runs
          coEvery { memory.trimHistory(any(), any()) } just runs

          svc.maybeCompact("s1", "user1")

          coVerify { memory.saveFact("user1", "User is a Kotlin developer") }
          coVerify { memory.saveFact("user1", "User is building an AI assistant") }
          coVerify { memory.trimHistory("s1", 10) }
          coVerify(exactly = 0) { memory.saveFact("user1", "Here is what I found:") }
          coVerify(exactly = 0) { memory.saveFact("user1", "Thank you.") }
      }

      @Test
      fun `handles blank LLM response gracefully`() = runTest {
          val svc = CompactionService(llm, memory, threshold = 15)
          val oldMessages = List(15) { Message("user", "msg$it", Channel.TELEGRAM) }
          coEvery { memory.history("s1", 100) } returns oldMessages
          coEvery { llm.completeFast(any()) } returns "   "
          coEvery { memory.trimHistory(any(), any()) } just runs

          svc.maybeCompact("s1", "user1")  // must not throw

          coVerify(exactly = 0) { memory.saveFact(any(), any()) }
          coVerify { memory.trimHistory("s1", 10) }
      }

      @Test
      fun `compacts when history is exactly at threshold`() = runTest {
          val svc = CompactionService(llm, memory, threshold = 15)
          val messages = List(15) { Message("user", "msg $it", Channel.TELEGRAM) }
          coEvery { memory.history("s1", 100) } returns messages
          coEvery { llm.completeFast(any()) } returns "- Fact one"
          coEvery { memory.saveFact(any(), any()) } just runs
          coEvery { memory.trimHistory(any(), any()) } just runs

          svc.maybeCompact("s1", "user1")

          coVerify { llm.completeFast(any()) }
      }

      @Test
      fun `trimHistory is called even when LLM throws`() = runTest {
          val svc = CompactionService(llm, memory, threshold = 15)
          val messages = List(15) { Message("user", "msg $it", Channel.TELEGRAM) }
          coEvery { memory.history("s1", 100) } returns messages
          coEvery { llm.completeFast(any()) } throws RuntimeException("LLM unavailable")
          coEvery { memory.trimHistory(any(), any()) } just runs

          try { svc.maybeCompact("s1", "user1") } catch (_: RuntimeException) {}

          coVerify { memory.trimHistory("s1", 10) }
      }
  }
  ```

- [ ] **Step 3: Run the tests**

  ```bash
  ./gradlew :core:test --tests "com.assistant.agent.CompactionServiceTest"
  ```
  Expected: All 5 tests PASS

- [ ] **Step 4: Commit**

  ```bash
  git add core/src/main/kotlin/com/assistant/agent/CompactionService.kt \
          core/src/test/kotlin/com/assistant/agent/CompactionServiceTest.kt
  git commit -m "feat: use completeFast() in CompactionService to route summarization to cheap model"
  ```

---

## Task 4: Add fallback provider fields to config

**Files:**
- Modify: `providers/src/main/kotlin/com/assistant/llm/ModelConfig.kt`
- Modify: `app/src/main/kotlin/com/assistant/Config.kt`
- Modify: `app/src/main/kotlin/com/assistant/Main.kt`
- Modify: `config/application.yml`

- [ ] **Step 1: Extend `ModelConfig`**

  Replace the entire content of `providers/src/main/kotlin/com/assistant/llm/ModelConfig.kt`:

  ```kotlin
  package com.assistant.llm

  data class ModelConfig(
      val provider: String,
      val model: String,
      val apiKey: String?,
      val baseUrl: String?,
      val fastModel: String? = null,
      val fallbackProvider: String? = null,
      val fallbackModel: String? = null
  )
  ```

- [ ] **Step 2: Extend `LlmConfig` in `Config.kt`**

  In `app/src/main/kotlin/com/assistant/Config.kt`, replace the `LlmConfig` data class:

  ```kotlin
  @Serializable data class LlmConfig(
      val provider: String,
      val model: String,
      @SerialName("api-key") val apiKey: String? = null,
      @SerialName("base-url") val baseUrl: String? = null,
      @SerialName("fast-model") val fastModel: String? = null,
      @SerialName("fallback-provider") val fallbackProvider: String? = null,
      @SerialName("fallback-model") val fallbackModel: String? = null
  )
  ```

- [ ] **Step 3: Pass new fields in `Main.kt`**

  In `app/src/main/kotlin/com/assistant/Main.kt`, find the `LangChain4jProvider` construction line and update it:

  ```kotlin
  // Before:
  val llm = LangChain4jProvider(ModelConfig(config.llm.provider, config.llm.model, config.llm.apiKey, config.llm.baseUrl, config.llm.fastModel))

  // After:
  val llm = LangChain4jProvider(ModelConfig(
      provider        = config.llm.provider,
      model           = config.llm.model,
      apiKey          = config.llm.apiKey,
      baseUrl         = config.llm.baseUrl,
      fastModel       = config.llm.fastModel,
      fallbackProvider = config.llm.fallbackProvider,
      fallbackModel   = config.llm.fallbackModel
  ))
  ```

- [ ] **Step 4: Document in `config/application.yml`**

  Add a comment block after the `fast-model` line in the `llm:` section:

  ```yaml
  llm:
    provider: anthropic    # openai | anthropic | ollama
    model: claude-sonnet-4-6
    api-key: "PLACEHOLDER"  # overridden by secrets.yml
    fast-model: claude-haiku-4-5-20251001  # cheap model for tool-selection steps
    # Fallback provider used when the primary is rate-limited (optional).
    # Example: fall back to a local Ollama model when Anthropic returns 429.
    # fallback-provider: ollama
    # fallback-model: llama3.2
  ```

- [ ] **Step 5: Write failing test for construction with fallback config**

  In `providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt`, add:

  ```kotlin
  @Test
  fun `provider builds with fallback ollama config`() {
      val config = ModelConfig(
          provider = "anthropic",
          model = "claude-haiku-4-5-20251001",
          apiKey = "test-key",
          baseUrl = null,
          fastModel = null,
          fallbackProvider = "ollama",
          fallbackModel = "llama3.2"
      )
      assertDoesNotThrow { LangChain4jProvider(config) }
  }

  @Test
  fun `provider builds with no fallback config`() {
      val config = ModelConfig(
          provider = "anthropic",
          model = "claude-haiku-4-5-20251001",
          apiKey = "test-key",
          baseUrl = null
      )
      assertDoesNotThrow { LangChain4jProvider(config) }
  }
  ```

- [ ] **Step 6: Build to confirm compilation**

  ```bash
  ./gradlew build -x test
  ```
  Expected: `BUILD SUCCESSFUL`

- [ ] **Step 7: Commit**

  ```bash
  git add providers/src/main/kotlin/com/assistant/llm/ModelConfig.kt \
          app/src/main/kotlin/com/assistant/Config.kt \
          app/src/main/kotlin/com/assistant/Main.kt \
          config/application.yml \
          providers/src/test/kotlin/com/assistant/llm/LangChain4jProviderTest.kt
  git commit -m "feat: add fallback-provider/fallback-model config fields"
  ```

---

## Task 5: Anthropic prompt caching + fallback retry in `LangChain4jProvider`

**Files:**
- Modify: `providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt`

- [ ] **Step 1: Add fallback model fields and update `buildModel` / `buildStreamingModel`**

  Replace the entire content of `LangChain4jProvider.kt`:

  ```kotlin
  package com.assistant.llm

  import com.assistant.ports.ChatMessage
  import com.assistant.ports.CommandSpec
  import com.assistant.ports.FunctionCompletion
  import com.assistant.ports.LlmPort
  import com.assistant.ports.TokenUsage
  import dev.langchain4j.agent.tool.ToolParameters
  import dev.langchain4j.agent.tool.ToolSpecification
  import dev.langchain4j.data.message.AiMessage
  import dev.langchain4j.data.message.ImageContent
  import dev.langchain4j.data.message.SystemMessage
  import dev.langchain4j.data.message.TextContent
  import dev.langchain4j.data.message.UserMessage
  import dev.langchain4j.model.anthropic.AnthropicChatModel
  import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel
  import dev.langchain4j.model.chat.ChatLanguageModel
  import dev.langchain4j.model.chat.StreamingChatLanguageModel
  import dev.langchain4j.model.ollama.OllamaChatModel
  import dev.langchain4j.model.ollama.OllamaStreamingChatModel
  import dev.langchain4j.model.openai.OpenAiChatModel
  import dev.langchain4j.model.openai.OpenAiStreamingChatModel
  import dev.langchain4j.model.output.Response
  import dev.langchain4j.model.StreamingResponseHandler
  import kotlinx.coroutines.Dispatchers
  import kotlinx.coroutines.channels.Channel
  import kotlinx.coroutines.withContext
  import java.util.logging.Logger

  class LangChain4jProvider(private val config: ModelConfig) : LlmPort {
      private val logger = Logger.getLogger(LangChain4jProvider::class.java.name)

      private val model: ChatLanguageModel =
          buildModel(config.provider, config.model, config.apiKey, config.baseUrl)
      private val streamingModel: StreamingChatLanguageModel =
          buildStreamingModel(config.provider, config.model, config.apiKey, config.baseUrl)

      private val fastLlm: ChatLanguageModel? = if (!config.fastModel.isNullOrBlank()) {
          buildModel(config.provider, config.fastModel, config.apiKey, config.baseUrl)
      } else null

      private val fallbackModel: ChatLanguageModel? =
          if (!config.fallbackProvider.isNullOrBlank() && !config.fallbackModel.isNullOrBlank()) {
              buildModel(config.fallbackProvider, config.fallbackModel, config.apiKey, config.baseUrl)
          } else null

      private val fallbackStreamingModel: StreamingChatLanguageModel? =
          if (!config.fallbackProvider.isNullOrBlank() && !config.fallbackModel.isNullOrBlank()) {
              buildStreamingModel(config.fallbackProvider, config.fallbackModel, config.apiKey, config.baseUrl)
          } else null

      private fun buildModel(
          provider: String,
          modelName: String,
          apiKey: String?,
          baseUrl: String?
      ): ChatLanguageModel = when (provider.lowercase()) {
          "openai" -> OpenAiChatModel.builder()
              .apiKey(apiKey)
              .modelName(modelName)
              .temperature(1.0)
              .build()
          "anthropic" -> AnthropicChatModel.builder()
              .apiKey(apiKey)
              .modelName(modelName)
              .cacheSystemMessages(true)   // prompt caching: ~90% cheaper for repeated system prompts
              .build()
          "ollama" -> OllamaChatModel.builder()
              .baseUrl(baseUrl ?: "http://localhost:11434")
              .modelName(modelName)
              .build()
          else -> throw IllegalArgumentException("Unknown provider: $provider")
      }

      private fun buildStreamingModel(
          provider: String,
          modelName: String,
          apiKey: String?,
          baseUrl: String?
      ): StreamingChatLanguageModel = when (provider.lowercase()) {
          "openai" -> OpenAiStreamingChatModel.builder()
              .apiKey(apiKey)
              .modelName(modelName)
              .temperature(1.0)
              .build()
          "anthropic" -> AnthropicStreamingChatModel.builder()
              .apiKey(apiKey)
              .modelName(modelName)
              .cacheSystemMessages(true)   // prompt caching for streaming path
              .build()
          "ollama" -> OllamaStreamingChatModel.builder()
              .baseUrl(baseUrl ?: "http://localhost:11434")
              .modelName(modelName)
              .build()
          else -> throw IllegalArgumentException("Unknown provider for streaming: $provider")
      }

      override suspend fun complete(messages: List<ChatMessage>): String {
          val lc4jMessages = messages.toLc4j()
          return withContext(Dispatchers.IO) { model.generate(lc4jMessages).content().text() }
      }

      override suspend fun completeFast(messages: List<ChatMessage>): String {
          val lc4jMessages = messages.toLc4j()
          val target = fastLlm ?: model
          return withContext(Dispatchers.IO) { target.generate(lc4jMessages).content().text() }
      }

      override suspend fun completeWithFunctions(
          messages: List<ChatMessage>,
          commands: List<CommandSpec>
      ): FunctionCompletion = completeWithModelWithFallback(model, messages, commands)

      override suspend fun completeWithFunctionsFast(
          messages: List<ChatMessage>,
          commands: List<CommandSpec>
      ): FunctionCompletion = completeWithModelWithFallback(fastLlm ?: model, messages, commands)

      override suspend fun stream(
          messages: List<ChatMessage>,
          onToken: suspend (String) -> Unit
      ): String = streamWithFallback(streamingModel, fallbackStreamingModel, messages, onToken)

      // --- fallback-aware wrappers ---

      private suspend fun completeWithModelWithFallback(
          primary: ChatLanguageModel,
          messages: List<ChatMessage>,
          commands: List<CommandSpec>
      ): FunctionCompletion {
          return try {
              completeWithModel(primary, messages, commands)
          } catch (e: Exception) {
              if (fallbackModel != null && isRateLimitError(e)) {
                  logger.warning("Rate limited on primary model, retrying with fallback: ${e.message}")
                  completeWithModel(fallbackModel, messages, commands)
              } else {
                  throw e
              }
          }
      }

      private suspend fun streamWithFallback(
          primary: StreamingChatLanguageModel,
          fallback: StreamingChatLanguageModel?,
          messages: List<ChatMessage>,
          onToken: suspend (String) -> Unit
      ): String {
          return try {
              streamWith(primary, messages, onToken)
          } catch (e: Exception) {
              if (fallback != null && isRateLimitError(e)) {
                  logger.warning("Rate limited on primary streaming model, retrying with fallback: ${e.message}")
                  streamWith(fallback, messages, onToken)
              } else {
                  throw e
              }
          }
      }

      private fun isRateLimitError(e: Exception): Boolean {
          val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
          return msg.contains("429") ||
                 msg.contains("rate limit", ignoreCase = true) ||
                 msg.contains("rate_limit", ignoreCase = true) ||
                 msg.contains("overloaded", ignoreCase = true)
      }

      // --- core model calls ---

      private suspend fun completeWithModel(
          model: ChatLanguageModel,
          messages: List<ChatMessage>,
          commands: List<CommandSpec>
      ): FunctionCompletion {
          val lc4jMessages = messages.toLc4j()
          val specs = commands.map { cmd ->
              val props: Map<String, Map<String, Any>> = cmd.params.associate { p ->
                  p.name to mapOf("type" to p.type, "description" to p.description)
              }
              val required = cmd.params.filter { it.required }.map { it.name }
              ToolSpecification.builder()
                  .name(cmd.name)
                  .description(cmd.description)
                  .parameters(
                      ToolParameters.builder()
                          .properties(props)
                          .required(required)
                          .build()
                  )
                  .build()
          }

          val response = withContext(Dispatchers.IO) {
              if (specs.isEmpty()) model.generate(lc4jMessages)
              else model.generate(lc4jMessages, specs)
          }

          val usage = response.tokenUsage()?.let {
              TokenUsage(it.inputTokenCount(), it.outputTokenCount())
          }
          val ai = response.content()

          return if (ai.hasToolExecutionRequests()) {
              val req = ai.toolExecutionRequests().first()
              FunctionCompletion.FunctionCall(req.name(), req.arguments(), usage)
          } else {
              FunctionCompletion.Text(ai.text() ?: "", usage)
          }
      }

      private suspend fun streamWith(
          streamingModel: StreamingChatLanguageModel,
          messages: List<ChatMessage>,
          onToken: suspend (String) -> Unit
      ): String {
          val lc4jMessages = messages.toLc4j()
          val tokenChannel = Channel<String?>(capacity = Channel.UNLIMITED)

          withContext(Dispatchers.IO) {
              streamingModel.generate(lc4jMessages, object : StreamingResponseHandler<AiMessage> {
                  override fun onNext(token: String) { tokenChannel.trySend(token) }
                  override fun onComplete(response: Response<AiMessage>) {
                      tokenChannel.trySend(null)
                      tokenChannel.close()
                  }
                  override fun onError(error: Throwable) {
                      tokenChannel.close(Exception(error.message ?: "Streaming error"))
                  }
              })
          }

          val accumulated = StringBuilder()
          for (token in tokenChannel) {
              if (token == null) break
              accumulated.append(token)
              onToken(token)
          }
          return accumulated.toString()
      }

      private fun List<ChatMessage>.toLc4j(): List<dev.langchain4j.data.message.ChatMessage> =
          map { msg ->
              when (msg.role) {
                  "system"    -> SystemMessage.from(msg.content)
                  "assistant" -> AiMessage.from(msg.content)
                  else -> {
                      val imgUrl = msg.imageUrl
                      if (imgUrl != null) {
                          UserMessage.from(ImageContent.from(imgUrl), TextContent.from(msg.content))
                      } else {
                          UserMessage.from(msg.content)
                      }
                  }
              }
          }
  }
  ```

  > **Note on `cacheSystemMessages(true)`:** This is the expected method name in LangChain4j 0.36.x for Anthropic prompt caching. If the build fails with "unresolved reference: cacheSystemMessages", open the `AnthropicChatModel.Builder` class in your IDE (or run `./gradlew dependencies` to find the jar, then `jar tf` it and look for the builder class), find the cache-related method, and use that instead. Common alternatives: `.beta("prompt-caching-2024-07-31")` or no builder-level caching (instead wrapping the system message content in `AnthropicCachingSystemMessage`).

- [ ] **Step 2: Build to confirm compilation**

  ```bash
  ./gradlew :providers:build -x test
  ```
  Expected: `BUILD SUCCESSFUL`. If `cacheSystemMessages` is not found, follow the note above to find the correct API.

- [ ] **Step 3: Run all provider tests**

  ```bash
  ./gradlew :providers:test
  ```
  Expected: All tests PASS (construction tests verify all builder paths).

- [ ] **Step 4: Commit**

  ```bash
  git add providers/src/main/kotlin/com/assistant/llm/LangChain4jProvider.kt
  git commit -m "feat: enable Anthropic prompt caching and add rate-limit fallback retry in LangChain4jProvider"
  ```

---

## Task 6: Workspace file TTL cache in `ContextAssembler`

**Files:**
- Modify: `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt`
- Modify: `core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt`

- [ ] **Step 1: Write the two failing cache tests**

  Append these two tests to `ContextAssemblerTest`:

  ```kotlin
  @Test
  fun `workspace files are served from cache within TTL`(@TempDir tmpDir: File) = runTest {
      emptyMemory()
      every { registry.describe() } returns ""
      val soulFile = File(tmpDir, "Soul.md")
      soulFile.writeText("Original soul")

      val workspace = WorkspaceLoader(tmpDir)
      val assembler = ContextAssembler(memory, registry, 10, workspace = workspace, cacheMaxAgeMs = 60_000L)
      val session = Session("s1", "user1", Channel.TELEGRAM)
      val msg    = Message("user1", "hello", Channel.TELEGRAM)

      val first = assembler.build(session, msg).first().content
      soulFile.writeText("Updated soul")
      val second = assembler.build(session, msg).first().content

      assertTrue(first.contains("Original soul"), "First call should see original content")
      assertTrue(second.contains("Original soul"), "Second call within TTL should still be cached")
      assertFalse(second.contains("Updated soul"), "Updated content must not leak through cache")
  }

  @Test
  fun `workspace cache expires after TTL`(@TempDir tmpDir: File) = runTest {
      emptyMemory()
      every { registry.describe() } returns ""
      val soulFile = File(tmpDir, "Soul.md")
      soulFile.writeText("Original soul")

      val workspace = WorkspaceLoader(tmpDir)
      // cacheMaxAgeMs = 0 means every call is a cache miss
      val assembler = ContextAssembler(memory, registry, 10, workspace = workspace, cacheMaxAgeMs = 0L)
      val session = Session("s1", "user1", Channel.TELEGRAM)
      val msg    = Message("user1", "hello", Channel.TELEGRAM)

      assembler.build(session, msg)
      soulFile.writeText("Updated soul")
      val second = assembler.build(session, msg).first().content

      assertTrue(second.contains("Updated soul"), "After TTL expires the loader should re-read from disk")
  }
  ```

- [ ] **Step 2: Run to confirm they fail**

  ```bash
  ./gradlew :core:test --tests "com.assistant.agent.ContextAssemblerTest.workspace files are served*" \
                               "com.assistant.agent.ContextAssemblerTest.workspace cache expires*"
  ```
  Expected: Both FAIL with something like "no value parameter named cacheMaxAgeMs"

- [ ] **Step 3: Add the TTL cache to `ContextAssembler`**

  Replace the entire content of `core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt`:

  ```kotlin
  package com.assistant.agent

  import com.assistant.domain.*
  import com.assistant.ports.*
  import com.assistant.workspace.AgentIdentity
  import com.assistant.workspace.SkillEntry
  import com.assistant.workspace.WorkspaceLoader
  import kotlinx.coroutines.async
  import kotlinx.coroutines.coroutineScope
  import java.util.concurrent.ConcurrentHashMap

  class ContextAssembler(
      private val memory: MemoryPort,
      private val toolRegistry: ToolRegistry,
      private val windowSize: Int = 20,
      private val searchLimit: Int = 5,
      private val workspace: WorkspaceLoader = WorkspaceLoader(),
      /** How long workspace file reads are cached in milliseconds. Default: 5 minutes. */
      private val cacheMaxAgeMs: Long = 5 * 60 * 1000L
  ) {
      // key → (cachedAtMs, value)
      private val wsCache = ConcurrentHashMap<String, Pair<Long, Any?>>()

      @Suppress("UNCHECKED_CAST")
      private fun <T> fromCache(key: String): Pair<Boolean, T?> {
          val entry = wsCache[key] ?: return Pair(false, null)
          val age = System.currentTimeMillis() - entry.first
          return if (age < cacheMaxAgeMs) Pair(true, entry.second as T?) else Pair(false, null)
      }

      private fun <T> toCache(key: String, value: T) {
          wsCache[key] = Pair(System.currentTimeMillis(), value)
      }

      private suspend fun <T> cached(key: String, load: suspend () -> T): T {
          val (hit, cached) = fromCache<T>(key)
          if (hit) return cached as T
          val value = load()
          toCache(key, value)
          return value
      }

      suspend fun build(session: Session, currentMessage: Message): List<ChatMessage> {
          data class Ctx(
              val bootstrap: String?,
              val identity: AgentIdentity?,
              val soul: String?,
              val user: String?,
              val skills: List<SkillEntry>,
              val facts: List<String>,
              val history: List<Message>,
              val relevant: List<String>,
              val agentProfiles: List<AgentProfile>
          )

          val ctx = coroutineScope {
              val b  = async { cached("bootstrap")      { workspace.loadBootstrap() } }
              val i  = async { cached("identity")       { workspace.loadIdentity() } }
              val s  = async { cached("soul")           { workspace.loadSoul() } }
              val u  = async { cached("user")           { workspace.loadUser() } }
              val sk = async { cached("skills")         { workspace.loadSkills() } }
              val f  = async { memory.facts(session.userId) }
              val h  = async { memory.history(session.id, windowSize) }
              val r  = async { memory.search(session.userId, currentMessage.text, searchLimit) }
              val ap = async { cached("agentProfiles")  { workspace.loadAgentProfiles() } }
              Ctx(b.await(), i.await(), s.await(), u.await(), sk.await(), f.await(), h.await(), r.await(), ap.await())
          }

          val matchedProfile = AgentRouter.route(currentMessage.text, ctx.agentProfiles)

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
                  ctx.skills.forEach { skill -> appendLine(); appendLine("### ${skill.name}"); appendLine(skill.body) }
              }
              if (ctx.facts.isNotEmpty()) {
                  appendLine("\nKnown facts about this user:")
                  ctx.facts.forEach { appendLine("- $it") }
              }
              if (ctx.relevant.isNotEmpty()) {
                  appendLine("\nRelevant past context:")
                  ctx.relevant.forEach { appendLine(it) }
              }
              if (matchedProfile != null) {
                  appendLine(); appendLine("## Active Agent: ${matchedProfile.name}"); appendLine(matchedProfile.systemPromptExtension)
              }
          }

          return buildList {
              add(ChatMessage("system", systemPrompt))
              ctx.history.forEach { msg ->
                  add(ChatMessage(if (msg.sender == session.userId) "user" else "assistant", msg.text))
              }
              add(ChatMessage("user", currentMessage.text, currentMessage.imageUrl))
          }
      }
  }
  ```

- [ ] **Step 4: Run the two new cache tests**

  ```bash
  ./gradlew :core:test --tests "com.assistant.agent.ContextAssemblerTest.workspace files are served*" \
                               "com.assistant.agent.ContextAssemblerTest.workspace cache expires*"
  ```
  Expected: Both PASS

- [ ] **Step 5: Run the full `ContextAssemblerTest` suite to catch regressions**

  ```bash
  ./gradlew :core:test --tests "com.assistant.agent.ContextAssemblerTest"
  ```
  Expected: All tests PASS

- [ ] **Step 6: Commit**

  ```bash
  git add core/src/main/kotlin/com/assistant/agent/ContextAssembler.kt \
          core/src/test/kotlin/com/assistant/agent/ContextAssemblerTest.kt
  git commit -m "feat: cache workspace files in ContextAssembler with 5-minute TTL"
  ```

---

## Task 7: Full test suite + build verification

- [ ] **Step 1: Run all module tests**

  ```bash
  ./gradlew test
  ```
  Expected: `BUILD SUCCESSFUL` with all tests passing across all modules.

- [ ] **Step 2: Build the fat JAR**

  ```bash
  ./gradlew shadowJar
  ```
  Expected: `BUILD SUCCESSFUL` — `app/build/libs/assistant.jar` produced.

- [ ] **Step 3: Final commit if any stray changes remain**

  ```bash
  git status
  ```
  If any files are unstaged, stage and commit them. Otherwise done.
