package com.assistant

import com.assistant.agent.ReflectionRunner
import com.assistant.agent.ReflectionService
import com.assistant.agent.ReflectionServiceConfig
import com.assistant.gateway.Gateway
import com.assistant.heartbeat.HeartbeatAgent
import com.assistant.heartbeat.HeartbeatConfig
import com.assistant.heartbeat.HeartbeatRunner
import com.assistant.llm.LangChain4jProvider
import com.assistant.memory.FeedbackStore
import com.assistant.memory.SqliteMemoryStore
import com.assistant.telegram.TelegramAdapter
import com.assistant.workspace.WorkspaceLoader
import java.io.File

fun startHeartbeat(
    config: AppConfig,
    gateway: Gateway,
    telegram: TelegramAdapter,
    workspace: WorkspaceLoader
): HeartbeatRunner {
    return HeartbeatRunner(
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
}

fun startReflection(
    config: AppConfig,
    llm: LangChain4jProvider,
    memory: SqliteMemoryStore,
    feedbackStore: FeedbackStore,
    workspace: WorkspaceLoader,
    telegram: TelegramAdapter
) {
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
        memory        = memory,
        feedbackStore = feedbackStore,
        workspace     = workspace,
        config        = reflectionCfg,
        notifyFn      = { text -> workspace.lastChatId()?.let { chatId -> telegram.sendProactive(chatId, text) } }
    )
    ReflectionRunner(reflectionCfg, reflectionService, "default").start()
}
