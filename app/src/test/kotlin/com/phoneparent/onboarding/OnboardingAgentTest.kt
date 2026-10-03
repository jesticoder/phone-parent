package com.phoneparent.onboarding

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AgentSettings
import com.phoneparent.agent.AnthropicMessagesClientFactory
import com.phoneparent.agent.FakeAgentSettingsStore
import com.phoneparent.agent.FakeApiKeyStore
import com.phoneparent.agent.fakeEndpoints
import com.phoneparent.agent.mockBaseUrls
import com.phoneparent.policy.OperatingMode
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
 * Drives the onboarding goals interview through the real Anthropic SDK against [MockWebServer]
 * serving canned Messages API responses — offline, never a live API call.
 */
class OnboardingAgentTest {

    private val json = ObjectMapper()
    private lateinit var server: MockWebServer
    private val claudeKeys = FakeApiKeyStore()
    private val settings = FakeAgentSettingsStore()
    private val catalog = AppCatalog(
        installed = mapOf(
            "com.example.dialer" to "Phone",
            "com.android.settings" to "Settings",
            "com.example.bank" to "My Bank",
            "com.zhiliaoapp.musically" to "TikTok"
        ),
        alreadyListed = setOf("com.example.dialer", "com.android.settings")
    )
    private val errors = mutableListOf<String>()
    private lateinit var agent: OnboardingAgent

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        agent = OnboardingAgent(
            clientFactory = AnthropicMessagesClientFactory(
                baseUrlFor = mockBaseUrls(server),
                timeout = Duration.ofSeconds(5),
                maxRetries = 0
            ),
            endpoints = fakeEndpoints(settings, claudeKeys),
            catalog = { catalog },
            onError = { message, _ -> errors += message }
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `an interview question is a plain reply with no draft`() {
        enqueue(text("What would you like that time back for?"))

        val reply = agent.send("I scroll TikTok for hours every evening")

        assertEquals(OnboardingReply.Reply("What would you like that time back for?", null), reply)
        val body = body(server.nextRequest())
        assertEquals("claude-sonnet-5", body["model"].asText())
        assertEquals(listOf("draft_goals"), body["tools"].map { it["name"].asText() })
        val system = body["system"][0]
        assertEquals("ephemeral", system["cache_control"]["type"].asText())
        assertTrue(system["text"].asText().contains(OnboardingAgent.OPENING))
        val sent = body.toString()
        catalog.installed.keys.forEach { assertFalse("$it leaked", sent.contains(it)) }
        assertFalse(sent.contains("My Bank"))
    }

    @Test
    fun `draft_goals produces a rendered draft, suggestions, and a tool result the model reads`() {
        enqueue(
            toolUse(
                "toolu_1",
                """{"goals":["At most an hour a day outside calls and maps"],"why":"I want my evenings for reading.",
                   "allowed_apps":[{"app":"Spotify","purpose":"music while running"}],
                   "hard_limits":["No TikTok"],"times_of_day":["After 22:00 only music"],
                   "never_blocked_suggestions":[{"app":"my bank","reason":"banking"}],
                   "suggested_mode":"flexible","mode_reason":"You want help steering, not a fixed list."}"""
            )
        )
        enqueue(text("Here's your draft; change anything you like."))

        val reply = agent.send("That's all, write it up") as OnboardingReply.Reply

        val draft = checkNotNull(reply.draft)
        assertEquals("Here's your draft; change anything you like.", reply.text)
        assertEquals(listOf("At most an hour a day outside calls and maps"), draft.document.goals)
        assertEquals(listOf(AllowedUse("Spotify", "music while running")), draft.document.allowedApps)
        assertEquals(listOf(AppSuggestion("com.example.bank", "banking")), draft.suggestions)
        assertEquals(OperatingMode.FLEXIBLE, draft.suggestedMode)
        assertTrue(draft.text.startsWith("# My phone goals"))

        server.nextRequest()
        val second = body(server.nextRequest())
        val result = second["messages"][2]["content"][0]
        assertEquals("tool_result", result["type"].asText())
        assertEquals("toolu_1", result["tool_use_id"].asText())
        assertFalse(result.path("is_error").asBoolean(false))
    }

    @Test
    fun `suggested names are matched locally, unmatched or ambiguous ones kept as unmatched, listed ones dropped`() {
        val withTwin = catalog.copy(installed = catalog.installed + ("com.other.bank" to "Other Bank") + ("com.second.bank" to "Other Bank"))
        val parsed = OnboardingAgent.parseDraft(
            mapOf(
                "goals" to listOf("Less scrolling"),
                "why" to "",
                "never_blocked_suggestions" to listOf(
                    mapOf("app" to "Phone", "reason" to "calls"),
                    mapOf("app" to "My Bank", "reason" to "banking"),
                    mapOf("app" to "Other Bank", "reason" to "savings"),
                    mapOf("app" to "Authenticator", "reason" to "2FA")
                )
            ),
            withTwin
        )

        assertEquals(listOf(AppSuggestion("com.example.bank", "banking")), parsed.draft.suggestions)
        assertEquals(listOf("Other Bank", "Authenticator"), parsed.draft.unmatchedApps)
        assertFalse(parsed.summary.contains("Authenticator"))
    }

    @Test
    fun `switching provider mid-chat keeps the conversation without the old model's thinking`() {
        enqueue(
            message(
                """[{"type":"thinking","thinking":"They mean evenings.","signature":"sig_1"},
                    {"type":"redacted_thinking","data":"opaque"},
                    {"type":"text","text":"Why evenings?"}]""",
                "end_turn"
            )
        )
        enqueue(text("Got it."))
        enqueue(text("Noted."))

        agent.send("I scroll every evening")
        settings.settings = AgentSettings(provider = AgentProvider.OPENROUTER)
        agent.send("I want to read instead")
        agent.send("And sleep earlier")

        server.nextRequest()
        val afterSwitch = body(server.nextRequest())["messages"]
        assertEquals(3, afterSwitch.size())
        assertEquals("I scroll every evening", afterSwitch[0]["content"].asText())
        assertEquals(listOf("text"), afterSwitch[1]["content"].map { it["type"].asText() })
        assertEquals("Why evenings?", afterSwitch[1]["content"][0]["text"].asText())
        assertEquals("I want to read instead", afterSwitch[2]["content"].asText())
        assertEquals(5, body(server.nextRequest())["messages"].size())
    }

    @Test
    fun `the same model keeps its own thinking blocks`() {
        enqueue(
            message(
                """[{"type":"thinking","thinking":"They mean evenings.","signature":"sig_1"},
                    {"type":"text","text":"Why evenings?"}]""",
                "end_turn"
            )
        )
        enqueue(text("Got it."))

        agent.send("I scroll every evening")
        agent.send("I want to read instead")

        server.nextRequest()
        val history = body(server.nextRequest())["messages"]
        assertEquals(listOf("thinking", "text"), history[1]["content"].map { it["type"].asText() })
    }

    @Test
    fun `an invalid draft goes back to the model as an error result and produces no draft`() {
        enqueue(toolUse("toolu_1", """{"why":"no goals given","allowed_apps":[],"hard_limits":[],"times_of_day":[]}"""))
        enqueue(text("Sorry, what are your goals?"))

        val reply = agent.send("write it") as OnboardingReply.Reply

        assertNull(reply.draft)
        server.nextRequest()
        val result = body(server.nextRequest())["messages"][2]["content"][0]
        assertTrue(result["is_error"].asBoolean())
        assertTrue(result["content"].toString().contains("goals is required"))
    }

    @Test
    fun `an invalid suggested mode is refused rather than guessed`() {
        assertEquals(
            "suggested_mode must be \"commitment\" or \"flexible\", not \"lenient\"",
            runCatching {
                OnboardingAgent.parseDraft(
                    mapOf("goals" to listOf("x"), "why" to "", "suggested_mode" to "lenient"),
                    catalog
                )
            }.exceptionOrNull()?.message
        )
    }

    @Test
    fun `the user's own edits of the draft go along with the next message`() {
        enqueue(toolUse("toolu_1", """{"goals":["Less scrolling"],"why":"","allowed_apps":[],"hard_limits":[],"times_of_day":[]}"""))
        enqueue(text("Draft ready."))
        val draft = (agent.send("write it") as OnboardingReply.Reply).draft!!
        enqueue(text("Updated."))
        enqueue(text("Sure."))

        agent.send("make it stricter", currentDocument = draft.text)
        agent.send("and add mornings", currentDocument = draft.text + "\n- No phone before 9")

        repeat(2) { server.nextRequest() }
        val unedited = body(server.nextRequest())["messages"].last()["content"].asText()
        val edited = body(server.nextRequest())["messages"].last()["content"].asText()
        assertEquals("make it stricter", unedited)
        assertTrue(edited.contains("<current_document>"))
        assertTrue(edited.contains("- No phone before 9"))
        assertTrue(edited.endsWith("and add mornings"))
    }

    @Test
    fun `no key means no request and a pointer to writing by hand`() {
        claudeKeys.clear()

        val reply = agent.send("hello")

        assertTrue(reply is OnboardingReply.Failed)
        assertFalse(agent.available())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a rejected key fails cleanly and the failed turn isn't replayed`() {
        server.enqueue(MockResponse().setResponseCode(401).setHeader("content-type", "application/json")
            .setBody("""{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""))
        enqueue(text("Hi again."))

        val failed = agent.send("first")
        agent.send("second")

        assertEquals(OnboardingReply.Failed("The Claude API key was rejected."), failed)
        server.nextRequest()
        val messages = body(server.nextRequest())["messages"]
        assertEquals(1, messages.size())
        assertEquals("second", messages[0]["content"].asText())
    }

    @Test
    fun `it follows the provider and model set for the negotiation`() {
        settings.settings = AgentSettings(provider = AgentProvider.OPENROUTER)
        enqueue(text("Hi."))

        agent.send("hello")

        val request = server.nextRequest()!!
        assertEquals("/api/v1/messages", request.path)
        assertEquals("anthropic/claude-sonnet-5", body(request)["model"].asText())
    }

    @Test
    fun `a new draft resets an earlier confirmation and keeps only still-suggested ticks`() {
        val session = OnboardingSession(agent)
        session.state = session.state.copy(confirmedGoals = "old", acceptedSuggestions = setOf("com.example.bank", "com.gone"))
        val draft = GoalsDraft(
            GoalsDocument(listOf("Less scrolling"), "", emptyList(), emptyList(), emptyList()),
            listOf(AppSuggestion("com.example.bank", "banking")),
            listOf("Authenticator"),
            suggestedMode = null,
            modeReason = null
        )

        session.applyReply(OnboardingReply.Reply("Here it is.", draft))

        assertNull(session.state.confirmedGoals)
        assertEquals(setOf("com.example.bank"), session.state.acceptedSuggestions)
        assertEquals(listOf("Authenticator"), session.state.unmatchedSuggestions)
        assertEquals(draft.text, session.draftText)
        assertTrue(session.showingDraft)
    }

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setHeader("content-type", "application/json").setBody(body))
    }

    private fun text(reply: String): String = message("""[{"type":"text","text":${json.writeValueAsString(reply)}}]""", "end_turn")

    private fun toolUse(id: String, input: String): String =
        message("""[{"type":"tool_use","id":"$id","name":"draft_goals","input":$input}]""", "tool_use")

    private var messageCount = 0

    private fun message(content: String, stopReason: String): String =
        """{"id":"msg_${messageCount++}","type":"message","role":"assistant","model":"claude-sonnet-5",
           "content":$content,"stop_reason":"$stopReason","stop_sequence":null,
           "usage":{"input_tokens":100,"output_tokens":20,"cache_creation_input_tokens":0,"cache_read_input_tokens":0}}"""

    private fun body(request: RecordedRequest?): JsonNode {
        checkNotNull(request) { "expected a request" }
        return json.readTree(request.body.readUtf8())
    }

    private fun MockWebServer.nextRequest(): RecordedRequest? = takeRequest(1, TimeUnit.SECONDS)
}
