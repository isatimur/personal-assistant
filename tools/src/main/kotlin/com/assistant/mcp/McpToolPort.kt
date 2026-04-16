package com.assistant.mcp

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.ServerParameters
import io.modelcontextprotocol.client.transport.StdioClientTransport
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.logging.Logger

class McpToolPort private constructor(
    private val serverName: String,
    private val config: McpServerConfig,
    @Volatile private var client: McpSyncClient,
    initialCommands: List<CommandSpec>
) : ToolPort, java.io.Closeable {

    override val name: String get() = serverName
    override val description: String get() = "MCP server: $serverName"

    // Cached commands — updated on successful restart
    @Volatile private var cachedCommands: List<CommandSpec> = initialCommands

    // Circuit breaker state
    @Volatile private var deadUntil: Long = 0L
    @Volatile private var consecutiveFailures: Int = 0

    override fun commands(): List<CommandSpec> = cachedCommands

    override suspend fun execute(call: ToolCall): Observation {
        // Circuit breaker: skip retries during cooldown
        if (System.currentTimeMillis() < deadUntil) {
            val remainingSecs = (deadUntil - System.currentTimeMillis()) / 1000
            return Observation.Error("[$serverName] MCP server is temporarily unavailable (retry in ${remainingSecs}s)")
        }

        val mcpToolName = call.name.removePrefix("${serverName}_")
        return try {
            val result = withContext(Dispatchers.IO) {
                client.callTool(McpSchema.CallToolRequest(mcpToolName, call.arguments))
            }
            consecutiveFailures = 0  // reset on success
            val allContent = result.content()
            val text = allContent.filterIsInstance<McpSchema.TextContent>().joinToString("") { it.text() ?: "" }
            if (result.isError() == true) return Observation.Error(text.ifBlank { "MCP tool error (no message)" })
            if (text.isBlank() && allContent.isNotEmpty()) return Observation.Error("[$serverName] '${call.name}' returned non-text content")
            Observation.Success(text.ifBlank { "(no output)" })
        } catch (e: Exception) {
            logger.warning("[$serverName] callTool failed: ${e.message}")
            attemptRestart()
            Observation.Error(e.message ?: "Unknown error calling tool '${call.name}'")
        }
    }

    private suspend fun attemptRestart() {
        consecutiveFailures++
        if (consecutiveFailures > MAX_RESTART_ATTEMPTS) {
            deadUntil = System.currentTimeMillis() + DEAD_COOLDOWN_MS
            logger.warning("[$serverName] Max restart attempts reached. Cooling down for ${DEAD_COOLDOWN_MS / 1000}s")
            consecutiveFailures = 0
            return
        }

        val backoffMs = when (consecutiveFailures) {
            1 -> 1_000L
            2 -> 2_000L
            else -> 4_000L
        }
        logger.info("[$serverName] Attempting restart ${consecutiveFailures}/$MAX_RESTART_ATTEMPTS after ${backoffMs}ms")
        delay(backoffMs)

        try {
            val newClient = buildClient(config)
            runCatching { client.close() }
            client = newClient
            cachedCommands = newClient.listTools().tools().map { it.toCommandSpec(serverName) }
            consecutiveFailures = 0
            logger.info("[$serverName] Restarted successfully (${cachedCommands.size} tools)")
        } catch (e: Exception) {
            logger.warning("[$serverName] Restart attempt $consecutiveFailures failed: ${e.message}")
        }
    }

    override fun close() {
        runCatching { client.close() }
    }

    companion object {
        const val MAX_RESTART_ATTEMPTS = 3
        const val DEAD_COOLDOWN_MS = 60_000L

        private val logger = Logger.getLogger(McpToolPort::class.java.name)

        private fun buildClient(config: McpServerConfig): McpSyncClient {
            val params = ServerParameters.builder(config.command)
                .args(config.args)
                .env(config.env)
                .build()
            val transport = StdioClientTransport(params)
            val client: McpSyncClient = McpClient.sync(transport).build()
            client.initialize()
            return client
        }

        /**
         * Creates an [McpToolPort] by launching the subprocess described by [config].
         * Returns `null` if the server cannot be started.
         */
        fun create(config: McpServerConfig): McpToolPort? {
            return try {
                val client = buildClient(config)
                val commands = try {
                    client.listTools().tools().map { it.toCommandSpec(config.name) }
                } catch (e: Exception) {
                    logger.warning("[${config.name}] Failed to list tools: ${e.message}")
                    emptyList()
                }
                McpToolPort(config.name, config, client, commands)
            } catch (e: Exception) {
                logger.warning("Failed to start MCP server '${config.name}': ${e.message}")
                null
            }
        }

        /**
         * Test-only factory: creates an [McpToolPort] with a pre-built client and lazy-fetched
         * command list. Allows unit tests to inject mock clients without spawning a subprocess.
         */
        internal fun createForTesting(serverName: String, client: McpSyncClient): McpToolPort {
            val stubConfig = McpServerConfig(name = serverName, command = "test-stub")
            val commands = try {
                client.listTools().tools().map { it.toCommandSpec(serverName) }
            } catch (e: Exception) {
                emptyList()
            }
            return McpToolPort(serverName, stubConfig, client, commands)
        }
    }
}

// ── Private extension ─────────────────────────────────────────────────────────

private fun McpSchema.Tool.toCommandSpec(serverName: String): CommandSpec {
    val schema = inputSchema()
    val properties: Map<String, Any> = schema?.properties() ?: emptyMap()
    val required: Set<String> = schema?.required()?.toSet() ?: emptySet()
    val params = properties.map { (propName, propValue) ->
        @Suppress("UNCHECKED_CAST")
        val propMap = propValue as? Map<String, Any> ?: emptyMap()
        val jsonType = propMap["type"] as? String ?: "string"
        val mappedType = when (jsonType) {
            "integer" -> "integer"
            "boolean" -> "boolean"
            else -> "string"
        }
        ParamSpec(
            name = propName,
            type = mappedType,
            description = propMap["description"] as? String ?: propName,
            required = propName in required
        )
    }
    return CommandSpec(name = "${serverName}_${name()}", description = description() ?: "", params = params)
}
