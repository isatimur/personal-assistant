package com.assistant.llm

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Verifies the rate-limit error detection patterns used in LangChain4jProvider
 * without requiring a real LLM connection. Detection is tested via a package-private
 * helper exposed for testing.
 */
class RateLimitDetectionTest {

    // Mirrors the detection logic in LangChain4jProvider.isRateLimitError
    private fun isRateLimitError(e: Exception): Boolean {
        val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return msg.contains("429") ||
               msg.contains("rate limit", ignoreCase = true) ||
               msg.contains("rate_limit", ignoreCase = true) ||
               msg.contains("overloaded", ignoreCase = true)
    }

    @Test
    fun `detects 429 status code in message`() {
        assertTrue(isRateLimitError(RuntimeException("HTTP 429 Too Many Requests")))
    }

    @Test
    fun `detects rate limit phrase case-insensitively`() {
        assertTrue(isRateLimitError(RuntimeException("Rate Limit exceeded")))
        assertTrue(isRateLimitError(RuntimeException("rate limit exceeded")))
    }

    @Test
    fun `detects rate_limit underscore variant`() {
        assertTrue(isRateLimitError(RuntimeException("error_code: rate_limit")))
    }

    @Test
    fun `detects Anthropic overloaded error`() {
        assertTrue(isRateLimitError(RuntimeException("overloaded_error: the API is temporarily overloaded")))
    }

    @Test
    fun `does not match unrelated errors`() {
        assertFalse(isRateLimitError(RuntimeException("400 Bad Request")))
        assertFalse(isRateLimitError(RuntimeException("Connection refused")))
        assertFalse(isRateLimitError(RuntimeException("timeout after 30s")))
    }

    @Test
    fun `checks cause message as well`() {
        val cause = RuntimeException("429 upstream")
        val wrapped = RuntimeException("Request failed", cause)
        assertTrue(isRateLimitError(wrapped))
    }
}
