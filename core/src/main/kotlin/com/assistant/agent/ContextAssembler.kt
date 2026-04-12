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

    private fun <T> putCache(key: String, value: T) {
        wsCache[key] = Pair(System.currentTimeMillis(), value)
    }

    private suspend fun <T> cached(key: String, load: suspend () -> T): T {
        val (hit, value) = fromCache<T>(key)
        if (hit) return value as T
        val fresh = load()
        putCache(key, fresh)
        return fresh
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
                appendLine()
                appendLine("## Skills")
                ctx.skills.forEach { skill ->
                    appendLine()
                    appendLine("### ${skill.name}")
                    appendLine(skill.body)
                }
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
                appendLine()
                appendLine("## Active Agent: ${matchedProfile.name}")
                appendLine(matchedProfile.systemPromptExtension)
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
