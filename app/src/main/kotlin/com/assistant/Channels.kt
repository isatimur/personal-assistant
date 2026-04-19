package com.assistant

import com.assistant.agent.TokenTracker
import com.assistant.discord.DiscordAdapter
import com.assistant.domain.Channel
import com.assistant.domain.Message
import com.assistant.gateway.Gateway
import com.assistant.memory.SqliteMemoryStore
import com.assistant.slack.SlackAdapter
import com.assistant.telegram.TelegramAdapter
import com.assistant.tts.OpenAiTtsProvider
import com.assistant.webchat.AgentInfo
import com.assistant.webchat.WebChatAdapter
import com.assistant.whatsapp.WhatsAppAdapter
import com.assistant.workspace.WorkspaceLoader
import java.io.File

fun buildTelegram(config: AppConfig, gateway: Gateway, memory: SqliteMemoryStore, tokenTracker: TokenTracker): TelegramAdapter {
    val voiceApiKey = if (config.voice.apiKey.isNotBlank()) config.voice.apiKey else config.llm.apiKey ?: ""
    val ttsProvider = if (config.voice.tts && voiceApiKey.isNotBlank()) OpenAiTtsProvider(voiceApiKey, voice = config.voice.voice) else null
    return TelegramAdapter(
        config.telegram.token, gateway, memory, config.telegram.timeoutMs,
        modelName = config.llm.model, tokenTracker = tokenTracker,
        voiceEnabled = config.voice.enabled, voiceApiKey = voiceApiKey, ttsPort = ttsProvider
    )
}

fun startOptionalChannels(config: AppConfig, gateway: Gateway) {
    if (config.discord.enabled) {
        DiscordAdapter(config.discord.token, gateway).also { discord ->
            discord.start { _, userId, text, imageUrl ->
                gateway.handle(Message(sender = userId, text = text, channel = Channel.DISCORD, imageUrl = imageUrl))
            }
            println("Discord adapter started")
        }
    }
    if (config.slack.enabled) {
        SlackAdapter(gateway, config.slack.botToken, config.slack.appToken).also { slack ->
            slack.start { _, userId, text, imageUrl ->
                gateway.handle(Message(sender = userId, text = text, channel = Channel.SLACK, imageUrl = imageUrl))
            }
            println("Slack adapter started")
        }
    }
    if (config.whatsapp.enabled) {
        WhatsAppAdapter(gateway, config.whatsapp.token, config.whatsapp.phoneNumberId, config.whatsapp.verifyToken, config.whatsapp.port).also { wa ->
            wa.start { _, userId, text, imageUrl ->
                gateway.handle(Message(sender = userId, text = text, channel = Channel.WHATSAPP, imageUrl = imageUrl))
            }
            println("WhatsApp adapter started on port ${config.whatsapp.port}")
        }
    }
}

fun startWebChat(config: AppConfig, gateway: Gateway, memory: SqliteMemoryStore, workspace: WorkspaceLoader, tokenTracker: TokenTracker, globalDir: File) {
    if (!config.webchat.enabled) return
    val agentInfoList: List<AgentInfo> = if (config.routing == null) {
        listOf(AgentInfo("default", listOf("telegram"), config.memory.dbPath.replace("~", System.getProperty("user.home"))))
    } else {
        val channelAgents = config.routing.channels.entries
            .groupBy({ it.value }, { it.key })
            .map { (agentName, channels) -> AgentInfo(agentName, channels, File(globalDir, "agents/$agentName/memory.db").absolutePath) }
        val coveredNames = channelAgents.map { it.name }.toSet()
        val defaultName = config.routing.default
        if (defaultName in coveredNames) channelAgents
        else channelAgents + AgentInfo(defaultName, emptyList(), File(globalDir, "agents/$defaultName/memory.db").absolutePath)
    }
    WebChatAdapter(gateway, config.webchat.port, config.webchat.basePath, config.webchat.password, memory, workspace, tokenTracker, agentInfoList).also { wc ->
        wc.start { _, userId, text, imageUrl ->
            gateway.handle(Message(sender = userId, text = text, channel = Channel.WEBCHAT, imageUrl = imageUrl))
        }
        println("WebChat UI started on http://localhost:${config.webchat.port}/")
    }
}
