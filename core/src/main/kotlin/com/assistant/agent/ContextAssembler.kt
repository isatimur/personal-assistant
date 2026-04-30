package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.workspace.AgentIdentity
import com.assistant.workspace.SkillManifestEntry
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

class ContextAssembler(
    private val memory: MemoryPort,
    private val toolRegistry: ToolRegistry,
    private val windowSize: Int = 20,
    private val searchLimit: Int = 5,
    private val workspace: WorkspaceLoader = WorkspaceLoader()
) {
    private data class FrozenContext(
        val systemPrompt: String,
        val agentProfiles: List<AgentProfile>
    )

    private val frozenContexts = ConcurrentHashMap<String, FrozenContext>()

    fun invalidate(sessionId: String) { frozenContexts.remove(sessionId) }

    suspend fun build(session: Session, currentMessage: Message): List<ChatMessage> {
        val frozen = frozenContexts[session.id] ?: run {
            val built = buildFrozenContext(session)
            frozenContexts.putIfAbsent(session.id, built) ?: built
        }

        data class PerMessageCtx(val history: List<Message>, val relevant: List<String>)
        val perMsg = coroutineScope {
            val h = async { memory.history(session.id, windowSize) }
            val r = async { memory.search(session.userId, currentMessage.text, searchLimit) }
            PerMessageCtx(h.await(), r.await())
        }

        val matchedProfile = AgentRouter.route(currentMessage.text, frozen.agentProfiles)

        return buildList {
            add(ChatMessage("system", frozen.systemPrompt))
            // Per-message context injected as synthetic exchange to preserve system prompt stability
            if (perMsg.relevant.isNotEmpty()) {
                val relevantText = "Relevant past context:\n" + perMsg.relevant.joinToString("\n")
                add(ChatMessage("user", relevantText))
                add(ChatMessage("assistant", "Understood, I'll keep that context in mind."))
            }
            if (matchedProfile != null) {
                add(ChatMessage("user", "Active mode: ${matchedProfile.name}\n${matchedProfile.systemPromptExtension}"))
                add(ChatMessage("assistant", "Understood, switching to ${matchedProfile.name} mode."))
            }
            perMsg.history.forEach { msg ->
                add(ChatMessage(if (msg.sender == session.userId) "user" else "assistant", msg.text))
            }
            add(ChatMessage("user", currentMessage.text, currentMessage.imageUrl))
        }
    }

    private suspend fun buildFrozenContext(session: Session): FrozenContext {
        data class Ctx(
            val bootstrap: String?,
            val identity: AgentIdentity?,
            val soul: String?,
            val user: String?,
            val skills: List<SkillManifestEntry>,
            val facts: List<String>,
            val agentProfiles: List<AgentProfile>
        )

        val ctx = coroutineScope {
            val b  = async { workspace.loadBootstrap() }
            val i  = async { workspace.loadIdentity() }
            val s  = async { workspace.loadSoul() }
            val u  = async { workspace.loadUser() }
            val sk = async { workspace.loadSkillManifest() }
            // facts frozen intentionally — mid-session writes appear in the next session's prompt
            val f  = async { memory.facts(session.userId) }
            val ap = async { workspace.loadAgentProfiles() }
            Ctx(b.await(), i.await(), s.await(), u.await(), sk.await(), f.await(), ap.await())
        }

        val systemPrompt = buildString {
            if (ctx.bootstrap != null) { appendLine(ctx.bootstrap); appendLine() }
            if (ctx.identity != null) {
                appendLine("Your name is ${ctx.identity.name} ${ctx.identity.emoji}. Your vibe: ${ctx.identity.vibe}.")
                appendLine()
            }
            if (ctx.soul != null) {
                appendLine(ctx.soul)
                appendLine()
            } else {
                appendLine("You are a personal AI assistant running locally. Use tools to take real actions.")
                appendLine()
            }
            if (ctx.user != null) {
                appendLine("## About you:")
                appendLine(ctx.user)
                appendLine()
            }
            appendLine("Available tools:\n${toolRegistry.describe()}")
            if (ctx.skills.isNotEmpty()) {
                appendLine(); appendLine("## Skills")
                ctx.skills.forEach { skill ->
                    appendLine("- ${skill.name} [${skill.type.name.lowercase()}]: ${skill.description}")
                }
            }
            if (ctx.facts.isNotEmpty()) {
                appendLine("\nKnown facts about this user:")
                ctx.facts.forEach { appendLine("- $it") }
            }
        }

        return FrozenContext(systemPrompt, ctx.agentProfiles)
    }
}
