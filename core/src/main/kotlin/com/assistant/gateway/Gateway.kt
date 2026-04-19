package com.assistant.gateway

import com.assistant.agent.AgentEngine
import com.assistant.domain.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

class Gateway(
    private val defaultEngine: AgentEngine,
    private val engineByChannel: Map<String, AgentEngine> = emptyMap(),
    private val sessionTtlMs: Long = 24 * 60 * 60 * 1000L,
    private val maxConcurrent: Int = 4,
    private val semaphoreTimeoutMs: Long = 5_000L
) {
    private val sessions   = ConcurrentHashMap<String, Session>()
    private val lastActive = ConcurrentHashMap<String, Long>()
    private val semaphore  = Semaphore(maxConcurrent)

    private fun engineFor(channel: Channel): AgentEngine =
        engineByChannel[channel.name.lowercase()] ?: defaultEngine

    private fun evictExpired() {
        val cutoff = System.currentTimeMillis() - sessionTtlMs
        sessions.entries.removeIf { (key, _) -> (lastActive[key] ?: 0L) < cutoff }
        lastActive.entries.removeIf { it.value < cutoff }
    }

    fun clearSession(sessionKey: String) {
        sessions.remove(sessionKey)
        lastActive.remove(sessionKey)
    }

    suspend fun handle(message: Message, onProgress: ((String) -> Unit)? = null): String {
        evictExpired()
        val key = "${message.channel}:${message.sender}"
        val session = sessions.getOrPut(key) { Session(id = key, userId = message.sender, channel = message.channel) }
        lastActive[key] = System.currentTimeMillis()

        val acquired = withTimeoutOrNull(semaphoreTimeoutMs) { semaphore.acquire() } != null
        if (!acquired) {
            return "I'm currently handling too many requests. Please try again in a moment."
        }
        return try {
            engineFor(message.channel).process(session, message, onProgress)
        } finally {
            semaphore.release()
        }
    }
}
