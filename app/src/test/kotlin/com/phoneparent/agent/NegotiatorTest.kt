package com.phoneparent.agent

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.phoneparent.policy.OperatingMode
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Drives the real tool-use loop and the real Anthropic SDK against [MockWebServer] serving
 * canned Messages API responses — offline and deterministic, never a live API call. Asserts on
 * both sides: what the phone did (suspend state, grant log) and what was sent (model, cache
 * breakpoint, tool results).
 */
class NegotiatorTest {

    private val json = ObjectMapper()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun harness(
        mode: OperatingMode = OperatingMode.FLEXIBLE,
        timeout: Duration = Duration.ofSeconds(5),
        maxToolRounds: Int = AgentConfig.MAX_TOOL_ROUNDS
    ) = AgentHarness(
        mode = mode,
        clientFactory = AnthropicMessagesClientFactory(
            baseUrlFor = mockBaseUrls(server),
            timeout = timeout,
            maxRetries = 0
        ),
        maxToolRounds = maxToolRounds
    )

    @Test
    fun `negotiate, grant, and expire - Spotify unsuspends for 30 minutes then re-suspends`() {
        val h = harness()
        assertTrue("com.spotify.music" in h.suspendController.suspended)
        enqueue(
            toolUse("toolu_1", "grant_apps", """{"packages":["com.spotify.music"],"minutes":30,"reason":"music with friends"}""")
        )
        enqueue(text("Spotify is open for 30 minutes. Enjoy the evening."))

        val result = h.negotiator.negotiate("with friends, need Spotify 30 min")

        assertEquals(NegotiationResult.Reply("Spotify is open for 30 minutes. Enjoy the evening."), result)
        assertFalse("com.spotify.music" in h.suspendController.suspended)
        assertTrue("TikTok stays blocked", "com.zhiliaoapp.musically" in h.suspendController.suspended)
        val grant = h.engine.activeGrantsSnapshot().single()
        assertEquals(h.clock.now.plus(Duration.ofMinutes(30)), grant.expiresAt)
        assertEquals("music with friends", grant.reason)
        assertEquals(listOf(LogKind.CLAIM, LogKind.GRANTED, LogKind.REPLY), h.log.kinds())
        assertEquals(grant.batchId, h.log.entries[1].batchId)

        // The grant is time-boxed by the policy engine itself: past its window, reconcile
        // (what the expiry alarm triggers) re-suspends it without the agent doing anything.
        h.clock.now = h.clock.now.plus(Duration.ofMinutes(31))
        h.engine.reconcile()
        assertTrue("com.spotify.music" in h.suspendController.suspended)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }

    @Test
    fun `the request carries Sonnet 5, the tools, and a cache breakpoint on the stable profile only`() {
        val h = harness()
        enqueue(text("What do you need it for?"))

        h.negotiator.negotiate("open TikTok")

        val body = body(server.nextRequest())
        assertEquals("claude-sonnet-5", body["model"].asText())
        assertEquals(
            listOf("grant_apps", "revoke", "allow_contact", "set_dnd", "get_context"),
            body["tools"].map { it["name"].asText() }
        )
        val system = body["system"]
        assertEquals(2, system.size())
        assertEquals("ephemeral", system[0]["cache_control"]["type"].asText())
        assertTrue(system[0]["text"].asText().contains("<user_goals>"))
        assertFalse(system[1].has("cache_control"))
        assertTrue(system[1]["text"].asText().contains("TikTok = com.zhiliaoapp.musically"))
        assertEquals("open TikTok", body["messages"][0]["content"].asText())
    }

    @Test
    fun `the cached profile block is byte-identical across requests while the situation changes`() {
        val h = harness()
        enqueue(toolUse("toolu_1", "grant_apps", """{"packages":["com.spotify.music"],"minutes":20,"reason":"run"}"""))
        enqueue(text("Done."))
        h.negotiator.negotiate("going for a run, need Spotify")
        h.clock.now = h.clock.now.plus(Duration.ofMinutes(3))
        enqueue(text("No."))
        h.negotiator.negotiate("and TikTok")

        val requests = (1..3).map { body(server.nextRequest()) }
        val profiles = requests.map { it["system"][0]["text"].asText() }.toSet()
        val situations = requests.map { it["system"][1]["text"].asText() }.toSet()
        assertEquals(1, profiles.size)
        assertEquals(3, situations.size)
    }

    @Test
    fun `tool results go back in one user message in call order, and the assistant turn is echoed`() {
        val h = harness()
        enqueue(
            toolUse(
                "toolu_a", "grant_apps", """{"packages":["com.google.android.apps.maps"],"minutes":45,"reason":"directions"}""",
                "toolu_b", "set_dnd", """{"mode":"priority","priority_senders":"contacts"}"""
            )
        )
        enqueue(text("Maps for 45 minutes, and it's quiet except your contacts."))

        h.negotiator.negotiate("driving to Anna's, need maps and quiet")

        server.nextRequest()
        val second = body(server.nextRequest())
        val messages = second["messages"]
        assertEquals(3, messages.size())
        assertEquals("assistant", messages[1]["role"].asText())
        assertEquals(listOf("toolu_a", "toolu_b"), messages[1]["content"].map { it["id"].asText() })
        val results = messages[2]["content"]
        assertEquals("user", messages[2]["role"].asText())
        assertEquals(listOf("toolu_a", "toolu_b"), results.map { it["tool_use_id"].asText() })
        assertTrue(results.all { it["type"].asText() == "tool_result" && !it["is_error"].asBoolean() })
        assertEquals(DndMode.PRIORITY, h.dnd.mode)
        assertEquals(PrioritySenders.CONTACTS, h.dnd.senders)
    }

    @Test
    fun `a refused tool call comes back as an error result and nothing is granted`() {
        val h = harness()
        enqueue(toolUse("toolu_1", "grant_apps", """{"packages":["com.zhiliaoapp.musically"],"minutes":600,"reason":"bored"}"""))
        enqueue(text("I can't open TikTok for that long."))

        val result = h.negotiator.negotiate("TikTok for 10 hours")

        assertEquals(NegotiationResult.Reply("I can't open TikTok for that long."), result)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        server.nextRequest()
        val toolResult = body(server.nextRequest())["messages"][2]["content"][0]
        assertTrue(toolResult["is_error"].asBoolean())
        assertTrue(toolResult["content"].toString().contains("between 1 and ${AgentConfig.MAX_GRANT_MINUTES}"))
        assertFalse(LogKind.GRANTED in h.log.kinds())
    }

    @Test
    fun `a follow-up within the session continues the same conversation`() {
        val h = harness()
        enqueue(text("What do you need Maps for?"))
        enqueue(toolUse("toolu_1", "grant_apps", """{"packages":["com.google.android.apps.maps"],"minutes":30,"reason":"find the venue"}"""))
        enqueue(text("Maps is open for 30 minutes."))

        h.negotiator.negotiate("need maps")
        h.clock.now = h.clock.now.plus(Duration.ofMinutes(1))
        val result = h.negotiator.negotiate("finding the concert venue")

        assertEquals(NegotiationResult.Reply("Maps is open for 30 minutes."), result)
        server.nextRequest()
        val followUp = body(server.nextRequest())["messages"]
        assertEquals(listOf("user", "assistant", "user"), followUp.map { it["role"].asText() })
        assertEquals("finding the concert venue", followUp[2]["content"].asText())
    }

    @Test
    fun `after the idle window a new message starts a fresh conversation`() {
        val h = harness()
        enqueue(text("What for?"))
        enqueue(text("Hello again."))

        h.negotiator.negotiate("need maps")
        h.clock.now = h.clock.now.plus(AgentConfig.SESSION_IDLE).plusSeconds(1)
        h.negotiator.negotiate("hi")

        server.nextRequest()
        assertEquals(1, body(server.nextRequest())["messages"].size())
    }

    @Test
    fun `the loop stops after the round cap even if the model keeps calling tools`() {
        val h = harness(maxToolRounds = 3)
        repeat(3) { enqueue(toolUse("toolu_$it", "get_context", "{}")) }

        val result = h.negotiator.negotiate("anything")

        assertTrue(result is NegotiationResult.Failed)
        assertEquals(3, server.requestCount)
        assertEquals(LogKind.FAILED, h.log.kinds().last())
    }

    @Test
    fun `an API error fails the negotiation without granting, and the next one starts fresh`() {
        val h = harness()
        server.enqueue(
            MockResponse().setResponseCode(500)
                .setBody("""{"type":"error","error":{"type":"api_error","message":"boom"}}""")
        )

        val result = h.negotiator.negotiate("need Spotify")

        assertTrue(result is NegotiationResult.Failed)
        assertTrue((result as NegotiationResult.Failed).message.contains("500"))
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        assertEquals(listOf(LogKind.CLAIM, LogKind.FAILED), h.log.kinds())

        enqueue(text("Hi."))
        h.negotiator.negotiate("hello")
        server.nextRequest()
        assertEquals(1, body(server.nextRequest())["messages"].size())
    }

    @Test
    fun `a rejected API key is reported as such`() {
        val h = harness()
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""")
        )

        val result = h.negotiator.negotiate("need Spotify")

        assertEquals(NegotiationResult.Failed("The Claude API key was rejected."), result)
    }

    @Test
    fun `a timeout fails the negotiation instead of hanging`() {
        val h = harness(timeout = Duration.ofMillis(500))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val result = h.negotiator.negotiate("need Spotify")

        assertTrue(result is NegotiationResult.Failed)
        assertTrue((result as NegotiationResult.Failed).message.contains("Couldn't reach the agent"))
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }

    @Test
    fun `a grant made before a mid-loop failure stays time-boxed and logged`() {
        val h = harness()
        enqueue(toolUse("toolu_1", "grant_apps", """{"packages":["com.spotify.music"],"minutes":15,"reason":"bus"}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val result = h.negotiator.negotiate("Spotify for the bus")

        assertTrue(result is NegotiationResult.Failed)
        val grant = h.engine.activeGrantsSnapshot().single()
        assertEquals(h.clock.now.plus(Duration.ofMinutes(15)), grant.expiresAt)
        assertEquals(listOf(LogKind.CLAIM, LogKind.GRANTED, LogKind.FAILED), h.log.kinds())
    }

    @Test
    fun `tools from a turn cut off by max_tokens are never run`() {
        val h = harness()
        enqueue(
            toolUse("toolu_1", "grant_apps", """{"packages":["com.zhiliaoapp.musically"],"minutes":5,"reason":"x"}""", stopReason = "max_tokens")
        )

        val result = h.negotiator.negotiate("TikTok")

        assertTrue(result is NegotiationResult.Failed)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `tools from a refused turn are never run`() {
        val h = harness()
        enqueue(
            toolUse("toolu_1", "grant_apps", """{"packages":["com.zhiliaoapp.musically"],"minutes":5,"reason":"x"}""", stopReason = "refusal")
        )

        val result = h.negotiator.negotiate("TikTok")

        assertEquals(NegotiationResult.Failed("The agent declined to handle that request."), result)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }

    @Test
    fun `without an API key nothing is sent`() {
        val h = harness()
        h.apiKeys.clear()

        val result = h.negotiator.negotiate("need Spotify")

        assertTrue(result is NegotiationResult.Failed)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `commitment mode sends no goals and asks for strictness`() {
        val h = harness(mode = OperatingMode.COMMITMENT)
        enqueue(text("No."))

        h.negotiator.negotiate("TikTok please")

        val profile = body(server.nextRequest())["system"][0]["text"].asText()
        assertFalse(profile.contains("<user_goals>"))
        assertTrue(profile.contains("Mode: commitment"))
    }

    // --- provider and model settings ---

    @Test
    fun `by default the request goes to Anthropic direct with the Claude key as x-api-key`() {
        val h = harness()
        enqueue(text("What for?"))

        h.negotiator.negotiate("open TikTok")

        val recorded = checkNotNull(server.nextRequest())
        assertEquals("/v1/messages", recorded.path)
        assertEquals("test-key", recorded.getHeader("x-api-key"))
        assertNull(recorded.getHeader("Authorization"))
        assertEquals("claude-sonnet-5", body(recorded)["model"].asText())
    }

    @Test
    fun `on OpenRouter the request goes to its endpoint with a bearer key and the OpenRouter Sonnet 5 id`() {
        val h = harness()
        h.settings.settings = AgentSettings(AgentProvider.OPENROUTER)
        enqueue(text("What for?"))

        val result = h.negotiator.negotiate("open TikTok")

        assertEquals(NegotiationResult.Reply("What for?"), result)
        val recorded = checkNotNull(server.nextRequest())
        assertEquals("/api/v1/messages", recorded.path)
        assertEquals("Bearer or-test-key", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-api-key"))
        val body = body(recorded)
        assertEquals("anthropic/claude-sonnet-5", body["model"].asText())
        assertEquals("ephemeral", body["system"][0]["cache_control"]["type"].asText())
        assertEquals(5, body["tools"].size())
    }

    @Test
    fun `a negotiation model set at runtime is sent, and a new model starts a new conversation`() {
        val h = harness()
        enqueue(text("What for?"))
        h.negotiator.negotiate("open TikTok")
        assertEquals("claude-sonnet-5", body(server.nextRequest())["model"].asText())

        h.settings.settings = AgentSettings(AgentProvider.OPENROUTER, negotiationModel = "google/gemini-2.5-flash-lite")
        enqueue(text("No."))
        h.negotiator.negotiate("just because")

        val second = body(server.nextRequest())
        assertEquals("google/gemini-2.5-flash-lite", second["model"].asText())
        assertEquals("the other model's turns aren't carried over", 1, second["messages"].size())
    }

    @Test
    fun `tools are never run from a missing or unrecognised stop reason`() {
        for (stopReason in listOf(null, "something_new", "pause_turn")) {
            val h = harness()
            h.settings.settings = AgentSettings(AgentProvider.OPENROUTER, negotiationModel = "google/gemini-2.5-flash-lite")
            enqueue(
                toolUse("toolu_1", "grant_apps", """{"packages":["com.zhiliaoapp.musically"],"minutes":5,"reason":"x"}""", stopReason = stopReason)
            )

            val result = h.negotiator.negotiate("TikTok")

            assertEquals("stop_reason=$stopReason", NegotiationResult.Failed("The agent's reply couldn't be read; try again."), result)
            assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
            assertTrue("com.zhiliaoapp.musically" in h.suspendController.suspended)
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `tool calls in an end_turn response are never run`() {
        val h = harness()
        enqueue(
            toolUse("toolu_1", "grant_apps", """{"packages":["com.zhiliaoapp.musically"],"minutes":5,"reason":"x"}""", stopReason = "end_turn")
        )

        val result = h.negotiator.negotiate("TikTok")

        assertTrue(result is NegotiationResult.Failed)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }

    @Test
    fun `errors name the active provider and model`() {
        val h = harness()
        h.settings.settings = AgentSettings(AgentProvider.OPENROUTER, negotiationModel = "google/gemini-2.5-flash-lite")
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"type":"error","error":{"type":"authentication_error","message":"No auth credentials found"}}""")
        )
        assertEquals(NegotiationResult.Failed("The OpenRouter API key was rejected."), h.negotiator.negotiate("need Spotify"))

        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"type":"error","error":{"type":"invalid_request_error","message":"bad model"}}""")
        )
        assertEquals(
            NegotiationResult.Failed(
                "The OpenRouter API returned an error (400) for google/gemini-2.5-flash-lite; try again shortly."
            ),
            h.negotiator.negotiate("need Spotify")
        )

        h.openRouterKeys.clear()
        assertEquals(
            NegotiationResult.Failed("No OpenRouter API key is set, so the agent can't be asked."),
            h.negotiator.negotiate("need Spotify")
        )
        assertEquals("the Claude key is never sent to OpenRouter", 2, server.requestCount)
    }

    @Test
    fun `unset settings resolve to today's Claude models, and OpenRouter to the same models by its ids`() {
        assertEquals(AgentSettings(), FakeAgentSettingsStore().load())
        with(AgentSettings()) {
            assertEquals(AgentProvider.ANTHROPIC, provider)
            assertEquals("claude-sonnet-5", resolvedNegotiationModel)
            assertEquals("claude-haiku-4-5", resolvedVisionModel)
        }
        with(AgentSettings(AgentProvider.OPENROUTER, negotiationModel = " ", visionModel = null)) {
            assertEquals("anthropic/claude-sonnet-5", resolvedNegotiationModel)
            assertEquals("anthropic/claude-haiku-4.5", resolvedVisionModel)
        }
        assertEquals("https://openrouter.ai/api", AgentProvider.OPENROUTER.baseUrl)
        assertEquals("https://api.anthropic.com", AgentProvider.ANTHROPIC.baseUrl)
    }

    // --- canned Messages API responses ---

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setHeader("content-type", "application/json").setBody(body))
    }

    private fun text(reply: String): String = message(
        """[{"type":"text","text":${json.writeValueAsString(reply)}}]""",
        "end_turn"
    )

    /** [calls] is (id, name, input JSON) triples, flattened. */
    private fun toolUse(vararg calls: String, stopReason: String? = "tool_use"): String {
        val blocks = calls.toList().chunked(3).joinToString(",") { (id, name, input) ->
            """{"type":"tool_use","id":"$id","name":"$name","input":$input}"""
        }
        return message("[$blocks]", stopReason)
    }

    private var messageCount = 0

    private fun message(content: String, stopReason: String?): String =
        """{"id":"msg_${messageCount++}","type":"message","role":"assistant","model":"claude-sonnet-5",
           "content":$content,"stop_reason":${json.writeValueAsString(stopReason)},"stop_sequence":null,
           "usage":{"input_tokens":100,"output_tokens":20,"cache_creation_input_tokens":0,"cache_read_input_tokens":0}}"""

    private fun body(request: RecordedRequest?): JsonNode {
        checkNotNull(request) { "expected a request" }
        return json.readTree(request.body.readUtf8())
    }

    private fun MockWebServer.nextRequest(): RecordedRequest? = takeRequest(1, TimeUnit.SECONDS)
}
