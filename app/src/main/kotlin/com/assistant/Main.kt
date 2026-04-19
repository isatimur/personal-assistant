package com.assistant

import com.assistant.agent.*
import com.assistant.domain.Channel
import com.assistant.domain.Message
import com.assistant.domain.Session
import com.assistant.gateway.Gateway
import com.assistant.llm.EmbeddingConfig
import com.assistant.llm.LangChain4jEmbeddingProvider
import com.assistant.llm.LangChain4jProvider
import com.assistant.llm.ModelConfig
import com.assistant.memory.FeedbackStore
import com.assistant.memory.SqliteMemoryStore
import com.assistant.ports.EnginePlugin
import com.assistant.reminder.ReminderManager
import com.assistant.tools.MetricsTool
import com.assistant.tools.agent.AskAgentTool
import com.assistant.tools.knowledge.KnowledgeIngestTool
import com.assistant.workspace.WorkspaceLoader
import java.io.File
import java.nio.file.Paths
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

fun main() {
    val config = loadConfig(secretsPath = "config/secrets.yml")
    val pluginLoader = PluginLoader()
    val globalDir = File(System.getProperty("user.home"), ".assistant")

    val embeddingPort = config.embedding?.let {
        LangChain4jEmbeddingProvider(EmbeddingConfig(it.provider, it.model, it.apiKey, it.baseUrl))
    }
    val llm = LangChain4jProvider(ModelConfig(
        config.llm.provider, config.llm.model, config.llm.apiKey, config.llm.baseUrl,
        config.llm.fastModel
    ))

    val healthServer = if (config.health.enabled) {
        HealthServer(config.health.port).also { it.start() }
    } else null

    val baseTools = buildBaseTools(config, globalDir, pluginLoader)

    val defaultPlugins: List<EnginePlugin> = listOf(LoggingPlugin())
    lateinit var gateway: Gateway
    lateinit var activeMemory: SqliteMemoryStore
    lateinit var activeTokenTracker: TokenTracker
    var activeFeedbackStore: FeedbackStore? = null

    if (config.routing == null) {
        val dbPath = config.memory.dbPath.replace("~", System.getProperty("user.home"))
        File(dbPath).parentFile.mkdirs()
        val memory = SqliteMemoryStore(dbPath, embeddingPort).also { it.init() }
        val feedbackStore = FeedbackStore(dbPath).also { it.init() }
        val feedbackPlugin = FeedbackPlugin(feedbackStore, "default")
        activeFeedbackStore = feedbackStore
        val tokenTracker = TokenTracker()
        val metricsTool = MetricsTool(feedbackStore, tokenTracker, "default")
        val tools = buildList {
            addAll(if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools)
            add(metricsTool)
        }
        val registry = ToolRegistry(tools)
        val workspace = WorkspaceLoader(globalDir)
        val assembler = ContextAssembler(memory, registry, config.memory.windowSize, config.memory.searchLimit, workspace)
        val compaction = CompactionService(llm, memory, threshold = 15)
        val engine = AgentEngine(llm, memory, registry, assembler, compactionService = compaction, tokenTracker = tokenTracker, plugins = listOf(LoggingPlugin(), feedbackPlugin), toolTimeoutMs = config.tools.toolTimeoutMs)
        gateway = Gateway(engine, maxConcurrent = config.routing?.maxConcurrent ?: 4)
        activeMemory = memory
        activeTokenTracker = tokenTracker
    } else {
        val routing = config.routing
        val allAgentNames = (routing.channels.values + routing.default).toSet()
        val baseStacks = allAgentNames.associateWith { buildAgentEngine(it, config, llm, baseTools, embeddingPort, globalDir, defaultPlugins) }

        val busScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val bus: AgentBus
        val grpcServer: AgentGrpcServer?
        val localAgentName: String?

        if (routing.grpc.enabled) {
            val registry: AgentRegistry = when (routing.discovery) {
                "filesystem" -> FileSystemAgentRegistry()
                else -> StaticAgentRegistry(routing.remoteAgents)
            }
            bus = GrpcAgentBus(registry)
            localAgentName = baseStacks.keys.firstOrNull() ?: error("gRPC mode requires at least one agent")
            grpcServer = AgentGrpcServer(routing.grpc.port, registry, localAgentName)
        } else {
            bus = InProcessAgentBus(busScope)
            grpcServer = null
            localAgentName = null
        }

        val finalStacks = if (routing.messaging.enabled) {
            baseStacks.mapValues { (agentName, stack) ->
                val allTools = stack.tools + AskAgentTool(bus, agentName, routing.messaging.timeoutMs, routing.messaging.ephemeral)
                val newRegistry = ToolRegistry(allTools)
                val newAssembler = ContextAssembler(stack.memory, newRegistry, config.memory.windowSize, config.memory.searchLimit, stack.workspace)
                val newEngine = AgentEngine(llm, stack.memory, newRegistry, newAssembler, compactionService = stack.compaction, tokenTracker = stack.tokenTracker, plugins = stack.plugins, toolTimeoutMs = config.tools.toolTimeoutMs)
                stack.copy(engine = newEngine)
            }
        } else baseStacks

        if (routing.grpc.enabled) {
            val localStack = finalStacks[localAgentName!!]!!
            grpcServer!!.registerLocalAgent(localAgentName) { from, text, ephemeral ->
                val sessionKey = if (ephemeral) "AGENT:$from→$localAgentName:${java.util.UUID.randomUUID()}" else "AGENT:$from→$localAgentName"
                val session = Session(id = sessionKey, userId = from, channel = Channel.AGENT)
                localStack.engine.process(session, Message(sender = from, text = text, channel = Channel.AGENT))
            }
        } else {
            finalStacks.forEach { (agentName, stack) ->
                bus.registerAgent(agentName) { from, text, ephemeral ->
                    val sessionKey = if (ephemeral) "AGENT:$from→$agentName:${java.util.UUID.randomUUID()}" else "AGENT:$from→$agentName"
                    val session = Session(id = sessionKey, userId = from, channel = Channel.AGENT)
                    stack.engine.process(session, Message(sender = from, text = text, channel = Channel.AGENT))
                }
            }
        }
        grpcServer?.start()

        val defaultStack = finalStacks[routing.default]!!
        val engineByChannel = routing.channels.mapValues { (_, name) -> finalStacks[name]!!.engine }
        gateway = Gateway(defaultStack.engine, engineByChannel, maxConcurrent = routing.maxConcurrent)

        val telegramAgentName = routing.channels["telegram"] ?: routing.default
        val telegramStack = finalStacks[telegramAgentName]!!
        activeMemory = telegramStack.memory
        activeTokenTracker = telegramStack.tokenTracker
    }

    val workspace = WorkspaceLoader(globalDir)
    val telegram = buildTelegram(config, gateway, activeMemory, activeTokenTracker)
    val reminderManager = ReminderManager(
        persistFile = File(workspace.workspaceDir, "reminders.json"),
        send = { chatId, text -> telegram.sendProactive(chatId, text) }
    )
    telegram.reminderManager = reminderManager
    reminderManager.loadAndReschedule()

    pluginLoader.loadChannels().forEach { channel ->
        channel.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.PLUGIN, imageUrl = imageUrl))
        }
        println("Plugin channel started: ${channel.name}")
    }

    println("Personal assistant starting...")
    telegram.start { _, userId, text, imageUrl ->
        gateway.handle(Message(sender = userId, text = text, channel = Channel.TELEGRAM, imageUrl = imageUrl))
    }

    val heartbeat = startHeartbeat(config, gateway, telegram, workspace)
    heartbeat.start()

    if (activeFeedbackStore != null) {
        startReflection(config, llm, activeMemory, activeFeedbackStore!!, workspace, telegram)
    }

    startOptionalChannels(config, gateway)
    startWebChat(config, gateway, activeMemory, workspace, activeTokenTracker, globalDir)
    healthServer?.markReady()

    val mainScope = CoroutineScope(Dispatchers.Default)
    val watcher = ConfigWatcher(
        paths = listOf(Paths.get("config/application.yml"), Paths.get("config/secrets.yml")),
        scope = mainScope,
        onChange = {
            println("Config changed — restarting")
            workspace.lastChatId()?.let { chatId -> telegram.sendProactive(chatId, "Config reloaded — restarting...") }
            delay(500)
            exitProcess(0)
        }
    )
    Runtime.getRuntime().addShutdownHook(Thread {
        healthServer?.stop()
        baseTools.filterIsInstance<java.io.Closeable>().forEach { runCatching { it.close() } }
    })
    watcher.start()
}
