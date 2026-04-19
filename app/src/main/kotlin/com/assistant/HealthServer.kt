package com.assistant

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

class HealthServer(private val port: Int) {
    private val startTime = System.currentTimeMillis()
    private val ready = AtomicBoolean(false)
    @Volatile private var server: HttpServer? = null

    fun markReady() { ready.set(true) }

    fun start() {
        val s = try {
            HttpServer.create(InetSocketAddress(port), 0)
        } catch (e: java.net.BindException) {
            throw IllegalStateException("Health server failed to bind to port $port — is it already in use?", e)
        }

        s.createContext("/health") { exchange ->
            val uptime = (System.currentTimeMillis() - startTime) / 1000
            val body = """{"status":"ok","uptime_seconds":$uptime}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        s.createContext("/health/live") { exchange ->
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.close()
        }

        s.createContext("/health/ready") { exchange ->
            val isReady = ready.get()
            val code = if (isReady) 200 else 503
            val body = if (isReady) """{"status":"ok"}""" else """{"status":"starting"}"""
            val bytes = body.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        s.executor = null  // default single-threaded executor
        s.start()
        server = s
        println("Health server started on http://0.0.0.0:$port/health")
    }

    fun stop() { server?.stop(0) }
}
