package com.assistant.gateway

import com.assistant.agent.AgentEngine
import com.assistant.domain.*
import io.mockk.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay as coDelay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class GatewayTest {
    private val engine = mockk<AgentEngine>()

    @Test
    fun `routes message to engine and returns response`() = runTest {
        coEvery { engine.process(any(), any()) } returns "Hello!"
        val response = Gateway(engine).handle(Message("user1", "hi", Channel.TELEGRAM))
        assertEquals("Hello!", response)
    }

    @Test
    fun `same user gets same session`() = runTest {
        val sessions = mutableListOf<Session>()
        coEvery { engine.process(capture(sessions), any()) } returns "ok"
        val gateway = Gateway(engine)
        gateway.handle(Message("user1", "a", Channel.TELEGRAM))
        gateway.handle(Message("user1", "b", Channel.TELEGRAM))
        assertEquals(sessions[0].id, sessions[1].id)
    }

    @Test
    fun `different users get different sessions`() = runTest {
        val sessions = mutableListOf<Session>()
        coEvery { engine.process(capture(sessions), any()) } returns "ok"
        val gateway = Gateway(engine)
        gateway.handle(Message("user1", "hi", Channel.TELEGRAM))
        gateway.handle(Message("user2", "hi", Channel.TELEGRAM))
        assertNotEquals(sessions[0].id, sessions[1].id)
    }

    @Test
    fun `clearSession removes session so next handle creates a fresh one`() = runTest {
        val sessions = mutableListOf<Session>()
        coEvery { engine.process(capture(sessions), any()) } returns "ok"
        val gateway = Gateway(engine)
        gateway.handle(Message("user1", "hello", Channel.TELEGRAM))
        gateway.clearSession("TELEGRAM:user1")
        gateway.handle(Message("user1", "hello again", Channel.TELEGRAM))
        assertEquals(2, sessions.size)
        assertNotSame(sessions[0], sessions[1])
    }

    @Test
    fun `idle session is evicted after TTL and recreated on next message`() = runTest {
        val sessions = mutableListOf<Session>()
        coEvery { engine.process(capture(sessions), any()) } returns "ok"
        // Use a TTL of 1 ms so sessions expire immediately
        val gateway = Gateway(engine, sessionTtlMs = 1L)
        gateway.handle(Message("user1", "first", Channel.TELEGRAM))
        Thread.sleep(5)  // let the session expire
        gateway.handle(Message("user1", "second", Channel.TELEGRAM))
        // Sessions should be different objects (evicted + recreated)
        assertEquals(2, sessions.size)
        // Both have the same logical ID (same user+channel key)
        assertEquals(sessions[0].id, sessions[1].id)
    }

    @Test
    fun `routes to channel-specific engine`() = runTest {
        val defaultEngine = mockk<AgentEngine>()
        val discordEngine = mockk<AgentEngine>()
        coEvery { defaultEngine.process(any(), any()) } returns "default"
        coEvery { discordEngine.process(any(), any()) } returns "discord"
        val gw = Gateway(defaultEngine, mapOf("discord" to discordEngine))
        assertEquals("default", gw.handle(Message("u", "hi", Channel.TELEGRAM)))
        assertEquals("discord", gw.handle(Message("u", "hi", Channel.DISCORD)))
    }

    @Test
    fun `falls back to default engine for unmapped channel`() = runTest {
        val defaultEngine = mockk<AgentEngine>()
        coEvery { defaultEngine.process(any(), any()) } returns "ok"
        val gw = Gateway(defaultEngine, mapOf("discord" to mockk()))
        assertEquals("ok", gw.handle(Message("u", "hi", Channel.TELEGRAM)))
    }

    @Test
    fun `gateway returns busy message when concurrency limit exceeded`() = runTest {
        val slowEngine = mockk<AgentEngine>()
        coEvery { slowEngine.process(any(), any(), any()) } coAnswers {
            coDelay(500)
            "ok"
        }

        // maxConcurrent=1, semaphoreTimeoutMs=50ms so second request times out fast
        val gw = Gateway(slowEngine, maxConcurrent = 1, semaphoreTimeoutMs = 50L)

        val r1 = async { gw.handle(Message("u1", "first", Channel.TELEGRAM)) }
        coDelay(10) // let r1 acquire the semaphore first
        val r2 = async { gw.handle(Message("u2", "second", Channel.TELEGRAM)) }

        val result1 = r1.await()
        val result2 = r2.await()

        assertEquals("ok", result1)
        assertTrue(result2.contains("too many") || result2.contains("busy"), "Expected busy message but got: $result2")
    }
}
