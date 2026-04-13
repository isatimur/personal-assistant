package com.assistant

import com.assistant.agent.*
import com.assistant.llm.LangChain4jEmbeddingProvider
import com.assistant.llm.LangChain4jProvider
import com.assistant.memory.SqliteMemoryStore
import com.assistant.mcp.McpServerLoader
import com.assistant.ports.EnginePlugin
import com.assistant.ports.ToolPort
import com.assistant.tools.MetricsTool
import com.assistant.tools.agent.AskAgentTool
import com.assistant.tools.email.EmailConfig
import com.assistant.tools.email.EmailTool
import com.assistant.tools.filesystem.FileSystemTool
import com.assistant.tools.github.GitHubTool
import com.assistant.tools.http.HttpTool
import com.assistant.tools.jira.JiraTool
import com.assistant.tools.knowledge.KnowledgeIngestTool
import com.assistant.tools.linear.LinearTool
import com.assistant.tools.shell.ShellTool
import com.assistant.tools.web.WebBrowserTool
import com.assistant.workspace.WorkspaceLoader
import java.io.File

data class AgentStack(
    val engine: AgentEngine,
    val memory: SqliteMemoryStore,
    val tokenTracker: TokenTracker,
    val tools: List<ToolPort>,
    val workspace: WorkspaceLoader,
    val compaction: CompactionService,
    val plugins: List<EnginePlugin>
)

fun buildBaseTools(config: AppConfig, globalDir: File, pluginLoader: PluginLoader): List<ToolPort> = buildList {
    add(FileSystemTool(config.tools.filesystem.allowedPaths))
    add(ShellTool(config.tools.shell.timeoutSeconds, config.tools.shell.maxOutputChars))
    add(WebBrowserTool(
        maxContentChars = config.tools.web.maxContentChars,
        searchProvider = config.tools.web.searchProvider,
        searchApiKey = config.tools.web.searchApiKey
    ))
    if (config.tools.http.enabled) add(HttpTool())
    if (config.tools.email.enabled) {
        add(EmailTool(EmailConfig(
            config.tools.email.imapHost, config.tools.email.imapPort,
            config.tools.email.smtpHost, config.tools.email.smtpPort,
            config.tools.email.username, config.tools.email.password
        )))
    }
    if (config.tools.github.enabled) add(GitHubTool(config.tools.github.token))
    if (config.tools.jira.enabled) add(JiraTool(config.tools.jira.baseUrl, config.tools.jira.email, config.tools.jira.apiToken))
    if (config.tools.linear.enabled) add(LinearTool(config.tools.linear.apiKey))
    addAll(pluginLoader.loadTools())
    addAll(McpServerLoader.load(globalDir))
}

fun buildAgentEngine(
    agentName: String,
    config: AppConfig,
    llm: LangChain4jProvider,
    baseTools: List<ToolPort>,
    embeddingPort: LangChain4jEmbeddingProvider?,
    globalDir: File,
    plugins: List<EnginePlugin> = emptyList()
): AgentStack {
    val agentDir = File(globalDir, "agents/$agentName").also { it.mkdirs() }
    val dbPath = File(agentDir, "memory.db").absolutePath
    val memory = SqliteMemoryStore(dbPath, embeddingPort).also { it.init() }
    val tools = if (config.tools.knowledge.enabled) baseTools + KnowledgeIngestTool(memory) else baseTools
    val registry = ToolRegistry(tools)
    val workspace = WorkspaceLoader(agentDir, fallbackDir = globalDir)
    val assembler = ContextAssembler(memory, registry, config.memory.windowSize, config.memory.searchLimit, workspace)
    val compaction = CompactionService(llm, memory, threshold = 15)
    val tracker = TokenTracker()
    val engine = AgentEngine(llm, memory, registry, assembler, compactionService = compaction, tokenTracker = tracker, plugins = plugins)
    return AgentStack(engine, memory, tracker, tools, workspace, compaction, plugins)
}
