package com.phoneparent.onboarding

import com.fasterxml.jackson.databind.ObjectMapper
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AnthropicMessagesClientFactory
import com.phoneparent.agent.mockBaseUrls
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.util.concurrent.TimeUnit

class ApiKeyCheckerTest {

    private lateinit var server: MockWebServer
    private lateinit var checker: ApiKeyChecker

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        checker = ApiKeyChecker(AnthropicMessagesClientFactory(mockBaseUrls(server), Duration.ofSeconds(2), maxRetries = 0))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `an answered request is a valid key, even one cut off at the token cap`() {
        server.enqueue(
            MockResponse().setHeader("content-type", "application/json").setBody(
                """{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-5","content":[],
                   "stop_reason":"max_tokens","stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":32}}"""
            )
        )

        assertEquals(KeyCheckResult.Valid, checker.check(AgentProvider.ANTHROPIC, " sk-test ", "claude-sonnet-5"))

        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("sk-test", request.getHeader("x-api-key"))
        val body = ObjectMapper().readTree(request.body.readUtf8())
        assertEquals("claude-sonnet-5", body["model"].asText())
        assertTrue(body["max_tokens"].asLong() <= 64)
    }

    @Test
    fun `a rejected key or model is invalid`() {
        server.enqueue(error(401, "authentication_error"))
        server.enqueue(error(404, "not_found_error"))

        assertTrue(checker.check(AgentProvider.ANTHROPIC, "bad", "claude-sonnet-5") is KeyCheckResult.Invalid)
        assertTrue(checker.check(AgentProvider.ANTHROPIC, "ok", "no-such-model") is KeyCheckResult.Invalid)
    }

    @Test
    fun `a server error or no connection leaves the key unchecked rather than invalid`() {
        server.enqueue(error(529, "overloaded_error"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        assertTrue(checker.check(AgentProvider.ANTHROPIC, "k", "claude-sonnet-5") is KeyCheckResult.Unchecked)
        assertTrue(checker.check(AgentProvider.ANTHROPIC, "k", "claude-sonnet-5") is KeyCheckResult.Unchecked)
    }

    @Test
    fun `an OpenRouter key goes as a bearer token`() {
        server.enqueue(error(401, "authentication_error"))

        checker.check(AgentProvider.OPENROUTER, "or-key", "anthropic/claude-sonnet-5")

        assertEquals("Bearer or-key", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("authorization"))
    }

    @Test
    fun `an empty key is refused without a request`() {
        assertTrue(checker.check(AgentProvider.ANTHROPIC, "  ", "claude-sonnet-5") is KeyCheckResult.Invalid)
        assertEquals(0, server.requestCount)
    }

    private fun error(code: Int, type: String) = MockResponse().setResponseCode(code)
        .setHeader("content-type", "application/json")
        .setBody("""{"type":"error","error":{"type":"$type","message":"x"}}""")
}
