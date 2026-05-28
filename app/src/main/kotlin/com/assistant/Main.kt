package com.assistant

import com.assistant.agent.*
import com.assistant.domain.Channel
import com.assistant.domain.Message
import com.assistant.domain.Session
import com.assistant.gateway.Gateway
import com.assistant.heartbeat.HeartbeatAgent
import com.assistant.heartbeat.HeartbeatConfig
import com.assistant.heartbeat.HeartbeatRunner
import com.assistant.llm.EmbeddingConfig
import com.assistant.llm.LangChain4jEmbeddingProvider
import com.assistant.llm.LangChain4jProvider
import com.assistant.llm.ModelConfig
import com.assistant.memory.FeedbackStore
import com.assistant.memory.SqliteMemoryStore
import com.assistant.ports.EnginePlugin
import com.assistant.ports.ToolPort
import com.assistant.reminder.ReminderManager
import com.assistant.discord.DiscordAdapter
import com.assistant.slack.SlackAdapter
import com.assistant.telegram.TelegramAdapter
import com.assistant.tts.OpenAiTtsProvider
import com.assistant.webchat.AgentInfo
import com.assistant.webchat.WebChatAdapter
import com.assistant.whatsapp.WhatsAppAdapter
import com.assistant.agent.SkillExtractionPlugin
import com.assistant.tools.MetricsTool
import com.assistant.tools.agent.AskAgentTool
import com.assistant.tools.skill.SkillTool
import com.assistant.tools.email.EmailConfig
import com.assistant.tools.email.EmailTool
import com.assistant.tools.filesystem.FileSystemTool
import com.assistant.tools.github.GitHubTool
import com.assistant.tools.jira.JiraTool
import com.assistant.tools.linear.LinearTool
import com.assistant.tools.shell.ShellTool
import com.assistant.tools.http.HttpTool
import com.assistant.agent.plugins.PlanningPlugin
import com.assistant.agent.plugins.SelfCritiquePlugin
import com.assistant.agent.plugins.TrajectoryPlugin
import com.assistant.tools.memory.SessionSearchTool
import com.assistant.tools.diff.DiffTool
import com.assistant.tools.docker.DockerTool
import com.assistant.tools.exec.PythonExecTool
import com.assistant.tools.git.GitTool
import com.assistant.tools.ishell.InteractiveShellTool
import com.assistant.tools.knowledge.KnowledgeIngestTool
import com.assistant.tools.notebook.NotebookTool
import com.assistant.tools.process.ProcessTool
import com.assistant.tools.todo.TodoTool
import com.assistant.tools.web.WebBrowserTool
import com.assistant.mcp.McpServerLoader
import com.assistant.workspace.WorkspaceLoader
import java.io.File
import java.nio.file.Paths
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class AgentStack(
    val engine: AgentEngine,
    val memory: SqliteMemoryStore,
    val tokenTracker: TokenTracker,
    val tools: List<ToolPort>,
    val workspace: WorkspaceLoader,
    val compaction: CompactionService,
    val plugins: List<EnginePlugin>
)

fun buildAgentEngine(
    agentName: String,
    config: AppConfig,
    llm: LangChain4jProvider,
    baseTools: List<ToolPort>,
    embeddingPort: LangChain4jEmbeddingProvider?,
    globalDir: File,
    scope: CoroutineScope,
    plugins: List<EnginePlugin> = emptyList()
): AgentStack {
    val agentDir = File(globalDir, "agents/$agentName").also { it.mkdirs() }
    val dbPath = File(agentDir, "memory.db").absolutePath
    val memory = SqliteMemoryStore(dbPath, embeddingPort).also { it.init() }
    val workspace = WorkspaceLoader(agentDir, fallbackDir = globalDir, consolidationLlm = llm)
    val allPlugins = plugins + SkillExtractionPlugin(llm, memory, workspace, scope)
    val tools = buildList {
        addAll(if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools)
        add(SkillTool(workspace))
        if (config.plugins.sessionSearch) add(SessionSearchTool(memory, agentName))
    }
    val registry = ToolRegistry(tools)
    val assembler = ContextAssembler(memory, registry, config.memory.windowSize, config.memory.searchLimit, workspace)
    val compaction = CompactionService(llm, memory, threshold = 15)
    val tracker = TokenTracker()
    val engine = AgentEngine(llm, memory, registry, assembler, compactionService = compaction, tokenTracker = tracker, plugins = allPlugins)
    return AgentStack(engine, memory, tracker, tools, workspace, compaction, allPlugins)
}

fun main() {
    val config = loadConfig(secretsPath = "config/secrets.yml")
    val pluginLoader = PluginLoader()

    val globalDir = File(System.getProperty("user.home"), ".assistant")
    val defaultUserId = "default"

    val embeddingPort = config.embedding?.let {
        LangChain4jEmbeddingProvider(EmbeddingConfig(it.provider, it.model, it.apiKey, it.baseUrl))
    }

    val llm = LangChain4jProvider(ModelConfig(config.llm.provider, config.llm.model, config.llm.apiKey, config.llm.baseUrl, config.llm.fastModel))

    // Base tools shared across all agents (no KnowledgeIngestTool — that is memory-specific)
    val baseTools: List<ToolPort> = buildList {
        add(FileSystemTool(config.tools.filesystem.allowedPaths))
        add(ShellTool(config.tools.shell.timeoutSeconds, config.tools.shell.maxOutputChars))
        add(WebBrowserTool(
            maxContentChars = config.tools.web.maxContentChars,
            searchProvider = config.tools.web.searchProvider,
            searchApiKey = config.tools.web.searchApiKey
        ))
        if (config.tools.http.enabled) {
            add(HttpTool())
        }
        if (config.tools.email.enabled) {
            add(EmailTool(EmailConfig(config.tools.email.imapHost, config.tools.email.imapPort,
                config.tools.email.smtpHost, config.tools.email.smtpPort,
                config.tools.email.username, config.tools.email.password)))
        }
        if (config.tools.github.enabled) {
            add(GitHubTool(config.tools.github.token))
        }
        if (config.tools.jira.enabled) {
            add(JiraTool(config.tools.jira.baseUrl, config.tools.jira.email, config.tools.jira.apiToken))
        }
        if (config.tools.linear.enabled) {
            add(LinearTool(config.tools.linear.apiKey))
        }
        if (config.tools.git.enabled) {
            add(GitTool(
                workDir = config.tools.git.workDir.replace("~", System.getProperty("user.home")),
                timeoutSeconds = config.tools.git.timeoutSeconds
            ))
        }
        if (config.tools.todo.enabled) {
            add(TodoTool(config.tools.todo.file))
        }
        if (config.tools.process.enabled) {
            add(ProcessTool())
        }
        if (config.tools.python.enabled) {
            add(PythonExecTool(config.tools.python.pythonBin, config.tools.python.timeoutMs))
        }
        if (config.tools.diff.enabled) {
            add(DiffTool())
        }
        if (config.tools.notebook.enabled) {
            add(NotebookTool())
        }
        if (config.tools.docker.enabled) {
            add(DockerTool(config.tools.docker.timeoutSeconds))
        }
        if (config.tools.ishell.enabled) {
            add(InteractiveShellTool(
                workDir = config.tools.ishell.workDir.replace("~", System.getProperty("user.home")),
                timeoutSeconds = config.tools.ishell.timeoutSeconds
            ))
        }
        addAll(pluginLoader.loadTools())
        addAll(McpServerLoader.load(globalDir))
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        baseTools.filterIsInstance<java.io.Closeable>().forEach { runCatching { it.close() } }
    })

    val appScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val defaultPlugins: List<EnginePlugin> = buildList {
        add(LoggingPlugin())
        if (config.plugins.planning) add(PlanningPlugin())
        if (config.plugins.selfCritique) add(SelfCritiquePlugin())
        if (config.plugins.trajectory.enabled) {
            val dir = File(config.plugins.trajectory.outputDir.replace("~", System.getProperty("user.home")))
            add(TrajectoryPlugin(dir))
        }
    }

    lateinit var gateway: Gateway
    lateinit var activeMemory: SqliteMemoryStore
    lateinit var activeTokenTracker: TokenTracker
    var activeFeedbackStore: FeedbackStore? = null

    if (config.routing == null) {
        // === LEGACY PATH ===
        val dbPath = config.memory.dbPath.replace("~", System.getProperty("user.home"))
        File(dbPath).parentFile.mkdirs()
        val memory = SqliteMemoryStore(dbPath, embeddingPort).also { it.init() }
        val feedbackStore = FeedbackStore(dbPath).also { it.init() }
        val feedbackPlugin = FeedbackPlugin(feedbackStore, defaultUserId)
        activeFeedbackStore = feedbackStore
        val tokenTracker = TokenTracker()
        val metricsTool = MetricsTool(feedbackStore, tokenTracker, defaultUserId)
        val workspace = WorkspaceLoader(globalDir, consolidationLlm = llm)
        val plugins: List<EnginePlugin> = listOf(LoggingPlugin(), feedbackPlugin, SkillExtractionPlugin(llm, memory, workspace, appScope))
        val tools: List<ToolPort> = buildList {
            addAll(if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools)
            add(metricsTool)
            add(SkillTool(workspace))
            if (config.plugins.sessionSearch) add(SessionSearchTool(memory, defaultUserId))
        }
        val registry = ToolRegistry(tools)
        val assembler = ContextAssembler(memory, registry, config.memory.windowSize, config.memory.searchLimit, workspace)
        val compaction = CompactionService(llm, memory, threshold = 15)
        val engine = AgentEngine(llm, memory, registry, assembler, compactionService = compaction, tokenTracker = tokenTracker, plugins = plugins)
        gateway = Gateway(engine)
        activeMemory = memory
        activeTokenTracker = tokenTracker
    } else {
        // === MULTI-AGENT ROUTING PATH ===
        val routing = config.routing
        val allAgentNames = (routing.channels.values + routing.default).toSet()
        val baseStacks = allAgentNames.associateWith { buildAgentEngine(it, config, llm, baseTools, embeddingPort, globalDir, appScope, defaultPlugins) }

        // Determine bus type: gRPC (cross-process) or in-process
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
            localAgentName = baseStacks.keys.firstOrNull()
                ?: error("gRPC mode requires at least one agent in routing config")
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
                val newEngine = AgentEngine(llm, stack.memory, newRegistry, newAssembler, compactionService = stack.compaction, tokenTracker = stack.tokenTracker, plugins = stack.plugins)
                stack.copy(engine = newEngine)
            }
        } else {
            baseStacks
        }

        // Register agents on the bus: gRPC mode registers only the local agent (one server = one local agent);
        // in-process mode registers all agents.
        if (routing.grpc.enabled) {
            val localStack = finalStacks[localAgentName!!]!!
            val localHandler: suspend (String, String, Boolean) -> String = { from, text, ephemeral ->
                val sessionKey = if (ephemeral) "AGENT:$from→$localAgentName:${java.util.UUID.randomUUID()}"
                                 else "AGENT:$from→$localAgentName"
                val session = Session(id = sessionKey, userId = from, channel = Channel.AGENT)
                localStack.engine.process(session, Message(sender = from, text = text, channel = Channel.AGENT))
            }
            grpcServer!!.registerLocalAgent(localAgentName, localHandler)
        } else {
            finalStacks.forEach { (agentName, stack) ->
                val handler: suspend (String, String, Boolean) -> String = { from, text, ephemeral ->
                    val sessionKey = if (ephemeral) "AGENT:$from→$agentName:${java.util.UUID.randomUUID()}"
                                     else "AGENT:$from→$agentName"
                    val session = Session(id = sessionKey, userId = from, channel = Channel.AGENT)
                    stack.engine.process(session, Message(sender = from, text = text, channel = Channel.AGENT))
                }
                bus.registerAgent(agentName, handler)
            }
        }

        // Start gRPC server after all agents are registered
        grpcServer?.start()

        val defaultStack = finalStacks[routing.default]!!
        val engineByChannel = routing.channels.mapValues { (_, name) -> finalStacks[name]!!.engine }
        gateway = Gateway(defaultStack.engine, engineByChannel)

        val telegramAgentName = routing.channels["telegram"] ?: routing.default
        val telegramStack = finalStacks[telegramAgentName]!!
        activeMemory = telegramStack.memory
        activeTokenTracker = telegramStack.tokenTracker
    }

    val workspace = WorkspaceLoader(globalDir, consolidationLlm = llm)

    val voiceApiKey = if (config.voice.apiKey.isNotBlank()) config.voice.apiKey
                      else config.llm.apiKey ?: ""

    val ttsProvider = if (config.voice.tts && voiceApiKey.isNotBlank()) {
        OpenAiTtsProvider(voiceApiKey, voice = config.voice.voice)
    } else null

    val telegram = TelegramAdapter(
        config.telegram.token,
        gateway,
        activeMemory,
        config.telegram.timeoutMs,
        modelName = config.llm.model,
        tokenTracker = activeTokenTracker,
        voiceEnabled = config.voice.enabled,
        voiceApiKey = voiceApiKey,
        ttsPort = ttsProvider
    )

    val reminderManager = ReminderManager(
        persistFile = File(workspace.workspaceDir, "reminders.json"),
        send = { chatId, text -> telegram.sendProactive(chatId, text) }
    )
    telegram.reminderManager = reminderManager
    reminderManager.loadAndReschedule()

    val pluginChannels = pluginLoader.loadChannels()
    pluginChannels.forEach { channel ->
        channel.start { _, userId, text, imageUrl ->
            val msg = Message(sender = userId, text = text, channel = Channel.PLUGIN, imageUrl = imageUrl)
            gateway.handle(msg)
        }
        println("Plugin channel started: ${channel.name}")
    }

    val heartbeat = HeartbeatRunner(
        config = HeartbeatConfig(
            enabled = config.heartbeat.enabled,
            every = config.heartbeat.every,
            time = config.heartbeat.time,
            cron = config.heartbeat.cron,
            agents = config.heartbeat.agents.map { a ->
                HeartbeatAgent(name = a.name, cron = a.cron, prompt = a.prompt, timezone = a.timezone)
            },
            prompt = config.heartbeat.prompt
        ),
        gateway = gateway,
        send = { text -> workspace.lastChatId()?.let { chatId -> telegram.sendProactive(chatId, text) } },
        chatIdFile = File(workspace.workspaceDir, "last-chat-id")
    )

    // Wire reflection runner (legacy path only)
    if (activeFeedbackStore != null) {
        val reflectionCfg = ReflectionServiceConfig(
            enabled       = config.reflection.enabled,
            cron          = config.reflection.cron,
            lookbackHours = config.reflection.lookbackHours,
            updateSoul    = config.reflection.updateSoul,
            updateSkills  = config.reflection.updateSkills,
            updateUser    = config.reflection.updateUser,
            dryRun        = config.reflection.dryRun
        )
        val reflectionService = ReflectionService(
            llm           = llm,
            memory        = activeMemory,
            feedbackStore = activeFeedbackStore!!,
            workspace     = workspace,
            config        = reflectionCfg,
            notifyFn      = { text -> workspace.lastChatId()?.let { chatId -> telegram.sendProactive(chatId, text) } }
        )
        ReflectionRunner(reflectionCfg, reflectionService, defaultUserId).start()
    }

    println("Personal assistant starting... Send a message on Telegram!")
    telegram.start { _, userId, text, imageUrl ->
        gateway.handle(Message(sender = userId, text = text, channel = Channel.TELEGRAM, imageUrl = imageUrl))
    }
    heartbeat.start()

    if (config.discord.enabled) {
        val discord = DiscordAdapter(config.discord.token, gateway)
        discord.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.DISCORD, imageUrl = imageUrl))
        }
        println("Discord adapter started")
    }

    if (config.slack.enabled) {
        val slack = SlackAdapter(gateway, config.slack.botToken, config.slack.appToken)
        slack.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.SLACK, imageUrl = imageUrl))
        }
        println("Slack adapter started")
    }

    if (config.webchat.enabled) {
        val agentInfoList: List<AgentInfo> = if (config.routing == null) {
            listOf(AgentInfo("default", listOf("telegram"),
                config.memory.dbPath.replace("~", System.getProperty("user.home"))))
        } else {
            val channelAgents = config.routing.channels.entries
                .groupBy({ it.value }, { it.key })
                .map { (agentName, channels) ->
                    val dbPath = File(globalDir, "agents/$agentName/memory.db").absolutePath
                    AgentInfo(agentName, channels, dbPath)
                }
            val coveredNames = channelAgents.map { it.name }.toSet()
            val defaultName = config.routing.default
            if (defaultName in coveredNames) {
                channelAgents
            } else {
                channelAgents + AgentInfo(defaultName, emptyList(),
                    File(globalDir, "agents/$defaultName/memory.db").absolutePath)
            }
        }
        val webchat = WebChatAdapter(
            gateway = gateway,
            port = config.webchat.port,
            basePath = config.webchat.basePath,
            password = config.webchat.password,
            memory = activeMemory,
            workspace = workspace,
            tokenTracker = activeTokenTracker,
            agents = agentInfoList
        )
        webchat.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.WEBCHAT, imageUrl = imageUrl))
        }
        println("WebChat UI started on http://localhost:${config.webchat.port}/")
    }

    if (config.whatsapp.enabled) {
        val whatsapp = WhatsAppAdapter(
            gateway,
            config.whatsapp.token,
            config.whatsapp.phoneNumberId,
            config.whatsapp.verifyToken,
            config.whatsapp.port
        )
        whatsapp.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.WHATSAPP, imageUrl = imageUrl))
        }
        println("WhatsApp adapter started on port ${config.whatsapp.port}")
    }

    val mainScope = CoroutineScope(Dispatchers.Default)
    val watcher = ConfigWatcher(
        paths = listOf(Paths.get("config/application.yml"), Paths.get("config/secrets.yml")),
        scope = mainScope,
        onChange = {
            println("Config changed — restarting")
            workspace.lastChatId()?.let { chatId ->
                telegram.sendProactive(chatId, "Config reloaded — restarting...")
            }
            delay(500)
            exitProcess(0)
        }
    )
    watcher.start()
}
