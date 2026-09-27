package com.phoneparent.monitor

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AgentSettings
import com.phoneparent.agent.AnthropicMessagesClientFactory
import com.phoneparent.agent.FakeAgentSettingsStore
import com.phoneparent.agent.FakeApiKeyStore
import com.phoneparent.agent.fakeEndpoints
import com.phoneparent.agent.mockBaseUrls
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The vision check drives the real Anthropic SDK against [MockWebServer] — offline, never a live
 * call. Asserts what is sent (Haiku 4.5, one base64 JPEG, the structured-output schema) and that
 * every failure comes back as "unsure", which never re-blocks.
 */
class VisionJudgeTest {

    private val json = ObjectMapper()
    private lateinit var server: MockWebServer
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun judge(
        keys: FakeApiKeyStore = FakeApiKeyStore(),
        settings: FakeAgentSettingsStore = FakeAgentSettingsStore()
    ) = VisionJudge(
        clientFactory = AnthropicMessagesClientFactory(
            baseUrlFor = mockBaseUrls(server),
            timeout = Duration.ofSeconds(5),
            maxRetries = 0
        ),
        endpoints = fakeEndpoints(settings, claudeKeys = keys)
    )

    private fun request() = VisionRequest(jpeg, "TikTok", "a recipe video for dinner", "Less short video.")

    @Test
    fun `sends one downscaled JPEG to Haiku 4_5 with the purpose, goals, and verdict schema`() {
        enqueue("""{"verdict":"off_goal","activity":"short_video"}""")

        val result = judge().judge(request())

        assertEquals(VisionResult(VisionVerdict.OFF_GOAL, "short_video"), result)
        val body = body()
        assertEquals("claude-haiku-4-5", body["model"].asText())
        assertFalse("no thinking config on Haiku", body.has("thinking"))
        val content = body["messages"][0]["content"]
        assertEquals("image", content[0]["type"].asText())
        assertEquals("base64", content[0]["source"]["type"].asText())
        assertEquals("image/jpeg", content[0]["source"]["media_type"].asText())
        assertEquals(Base64.getEncoder().encodeToString(jpeg), content[0]["source"]["data"].asText())
        val question = content[1]["text"].asText()
        assertTrue(question.contains("TikTok"))
        assertTrue(question.contains("\"a recipe video for dinner\""))
        assertTrue(question.contains("<user_goals>\nLess short video.\n</user_goals>"))
        val schema = body["output_config"]["format"]["schema"]
        assertEquals(listOf("on_goal", "off_goal", "unsure"), schema["properties"]["verdict"]["enum"].map { it.asText() })
        assertFalse(schema["additionalProperties"].asBoolean())
    }

    @Test
    fun `an on-goal answer is on goal`() {
        enqueue("""{"verdict":"on_goal","activity":"long_video"}""")

        assertEquals(VisionResult(VisionVerdict.ON_GOAL, "long_video"), judge().judge(request()))
    }

    @Test
    fun `an unknown activity label is dropped rather than kept`() {
        enqueue("""{"verdict":"on_goal","activity":"a video of Sam at the beach"}""")

        assertNull(judge().judge(request()).activity)
    }

    @Test
    fun `no API key skips the call and is unsure`() {
        assertEquals(VisionVerdict.UNSURE, judge(FakeApiKeyStore(null)).judge(request()).verdict)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an API error, an unreadable answer, or a truncated one is unsure`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"type":"error","error":{"type":"api_error","message":"x"}}"""))
        assertEquals(VisionVerdict.UNSURE, judge().judge(request()).verdict)

        enqueue("not json")
        assertEquals(VisionVerdict.UNSURE, judge().judge(request()).verdict)

        enqueue("""{"verdict":"off_goal"""", stopReason = "max_tokens")
        assertEquals(VisionVerdict.UNSURE, judge().judge(request()).verdict)
    }

    @Test
    fun `on OpenRouter the check goes to its endpoint with a bearer key and the OpenRouter Haiku id`() {
        enqueue("""{"verdict":"on_goal","activity":"reading"}""")

        val result = judge(settings = FakeAgentSettingsStore(AgentSettings(AgentProvider.OPENROUTER))).judge(request())

        assertEquals(VisionVerdict.ON_GOAL, result.verdict)
        val recorded = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("/api/v1/messages", recorded.path)
        assertEquals("Bearer or-test-key", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-api-key"))
        assertEquals("anthropic/claude-haiku-4.5", json.readTree(recorded.body.readUtf8())["model"].asText())
    }

    @Test
    fun `a vision model set at runtime is used on the next check`() {
        val settings = FakeAgentSettingsStore()
        val judge = judge(settings = settings)
        enqueue("""{"verdict":"on_goal","activity":"reading"}""")
        judge.judge(request())
        assertEquals("claude-haiku-4-5", body()["model"].asText())

        settings.settings = AgentSettings(AgentProvider.OPENROUTER, visionModel = "google/gemini-2.5-flash-lite")
        enqueue("""{"verdict":"on_goal","activity":"reading"}""")
        judge.judge(request())
        assertEquals("google/gemini-2.5-flash-lite", body()["model"].asText())
    }

    @Test
    fun `an unrecognised stop reason is unsure`() {
        enqueue("""{"verdict":"off_goal","activity":"short_video"}""", stopReason = "something_new")

        assertEquals(VisionVerdict.UNSURE, judge().judge(request()).verdict)
    }

    @Test
    fun `screenshots shrink to the max edge keeping their aspect, and small ones are left alone`() {
        assertEquals(461 to 1024, ScreenshotSizing.scaled(1080, 2400))
        assertEquals(1024 to 461, ScreenshotSizing.scaled(2400, 1080))
        assertEquals(720 to 1000, ScreenshotSizing.scaled(720, 1000))
    }

    private fun enqueue(text: String, stopReason: String = "end_turn") {
        server.enqueue(
            MockResponse().setHeader("content-type", "application/json").setBody(
                """{"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-4-5",
                   "content":[{"type":"text","text":${json.writeValueAsString(text)}}],
                   "stop_reason":"$stopReason","stop_sequence":null,
                   "usage":{"input_tokens":700,"output_tokens":12}}"""
            )
        )
    }

    private fun body(): JsonNode {
        val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) { "expected a request" }
        return json.readTree(request.body.readUtf8())
    }
}
