package com.phoneparent.onboarding

import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUnion
import com.anthropic.models.messages.ToolUseBlock
import com.fasterxml.jackson.core.type.TypeReference
import com.phoneparent.agent.AgentConfig
import com.phoneparent.agent.AgentEndpoints
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.MessagesClient
import com.phoneparent.agent.MessagesClientFactory
import com.phoneparent.policy.OperatingMode

/** An app the onboarding agent suggests for the never-blocked list; the user still has to tick it. */
data class AppSuggestion(val packageName: String, val reason: String)

/**
 * What one `draft_goals` call produced: the document plus the agent's non-binding setup suggestions.
 * [suggestions] are the app names the agent gave that matched exactly one installed app on the
 * phone; [unmatchedApps] are the names that didn't, shown to the user as such and never guessed.
 */
data class GoalsDraft(
    val document: GoalsDocument,
    val suggestions: List<AppSuggestion>,
    val unmatchedApps: List<String>,
    val suggestedMode: OperatingMode?,
    val modeReason: String?
) {
    val text: String get() = document.render()
}

/** How one chat message ended. */
sealed class OnboardingReply {
    /** The agent's reply, and the draft it produced on this turn, if it produced one. */
    data class Reply(val text: String, val draft: GoalsDraft?) : OnboardingReply()

    /** The message couldn't be answered; [message] is shown to the user, who can retry or write the goals by hand. */
    data class Failed(val message: String) : OnboardingReply()
}

/**
 * The phone's launchable packages with their labels, and the ones setup already lists (prefilled
 * defaults and pinned entries). Used only on the phone, to match the app names the agent suggests;
 * never sent to the provider.
 */
data class AppCatalog(val installed: Map<String, String>, val alreadyListed: Set<String>)

/**
 * Onboarding's goals interview: a short chat in which the model learns what the user wants from
 * their phone and then calls `draft_goals`, which this class turns into a [GoalsDraft] for the
 * user to edit, revise with the agent, and confirm. Separate from the negotiation agent on
 * purpose: it has no policy tools at all, so nothing it says or does can grant, block, or store
 * anything. Its only output is a draft; setup stores the user's confirmed text through
 * `PolicyEngine.completeSetup`, and its app and mode suggestions are only pre-labelled options on
 * the review step, which the user ticks or ignores.
 *
 * Runs on the same provider, key, and negotiation model as the negotiator ([AgentEndpoints], read
 * per message); the conversation carries over if those change mid-chat, minus the previous
 * model's thinking blocks, whose signatures only that model accepts. Nothing about the phone's
 * installed apps goes to the provider: the agent names apps in words, and [catalog] matches them
 * locally. Blocking; call it off the main thread.
 */
class OnboardingAgent(
    private val clientFactory: MessagesClientFactory,
    private val endpoints: AgentEndpoints,
    private val catalog: () -> AppCatalog,
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    private val session = mutableListOf<MessageParam>()
    private var sessionModel: Pair<AgentProvider, String>? = null
    private var userTurns = 0
    private var lastDraftText: String? = null

    /** Whether a key is set for the current provider, i.e. whether the chat can run at all. */
    fun available(): Boolean = endpoints.current().apiKey != null

    /**
     * Sends one user message. [currentDocument] is the draft as it stands in the editor: when the
     * user has edited it since the agent last drafted it, the edited text goes along so a revision
     * builds on their edits rather than overwriting them.
     */
    @Synchronized
    fun send(userText: String, currentDocument: String? = null): OnboardingReply {
        val text = userText.trim()
        if (text.isEmpty()) return OnboardingReply.Failed("Type a message first.")
        val endpoint = endpoints.current()
        val provider = endpoint.provider
        val model = endpoint.settings.resolvedNegotiationModel
        val apiKey = endpoint.apiKey
            ?: return OnboardingReply.Failed("No ${provider.keyLabel} is set; write your goals by hand instead.")
        if (userTurns >= MAX_USER_TURNS) {
            return OnboardingReply.Failed("This chat has run long. Edit the draft by hand, or confirm it as it is.")
        }
        userTurns++
        if (sessionModel != null && sessionModel != provider to model) {
            val kept = session.mapNotNull(::withoutThinking)
            session.clear()
            session += kept
        }
        sessionModel = provider to model

        val edited = currentDocument?.trim()?.takeIf { it.isNotEmpty() && it != lastDraftText?.trim() }
        val message = if (edited != null) {
            "I edited the draft myself; this is how it reads now:\n<current_document>\n$edited\n</current_document>\n\n$text"
        } else {
            text
        }

        val turnStart = session.size
        val result = try {
            runLoop(clientFactory.forKey(provider, apiKey), model, message)
        } catch (e: UnauthorizedException) {
            fail(e, "The ${provider.keyLabel} was rejected.")
        } catch (e: PermissionDeniedException) {
            fail(e, "The ${provider.keyLabel} isn't allowed to use $model.")
        } catch (e: RateLimitException) {
            fail(e, "The AI is rate-limited right now; try again in a minute.")
        } catch (e: AnthropicServiceException) {
            fail(e, "The ${provider.displayName} API returned an error (${e.statusCode()}); try again shortly.")
        } catch (e: AnthropicIoException) {
            fail(e, "Couldn't reach the AI (offline or timed out); try again, or write your goals by hand.")
        } catch (e: AnthropicException) {
            fail(e, "The AI's reply couldn't be read; try again.")
        } catch (e: Exception) {
            fail(e, "Something went wrong asking the AI; try again.")
        }
        when (result) {
            is OnboardingReply.Reply -> result.draft?.let { lastDraftText = it.text }
            // A half-finished exchange (a tool_use with no result) can't be continued; drop this turn.
            is OnboardingReply.Failed -> while (session.size > turnStart) session.removeAt(session.size - 1)
        }
        return result
    }

    private fun withoutThinking(message: MessageParam): MessageParam? {
        val blocks = message.content().blockParams().orElse(null) ?: return message
        val kept = blocks.filterNot { it.isThinking() || it.isRedactedThinking() }
        if (kept.isEmpty()) return null
        return message.toBuilder().content(MessageParam.Content.ofBlockParams(kept)).build()
    }

    private fun fail(e: Exception, message: String): OnboardingReply.Failed {
        onError("Onboarding chat failed: $message", e)
        return OnboardingReply.Failed(message)
    }

    private fun runLoop(client: MessagesClient, model: String, text: String): OnboardingReply {
        session += MessageParam.builder().role(MessageParam.Role.USER).content(text).build()
        var draft: GoalsDraft? = null

        repeat(MAX_TOOL_ROUNDS) {
            val response = client.create(request(model))
            val toolUses = response.content().mapNotNull { it.toolUse().orElse(null) }
            when (response.stopReason().orElse(null)) {
                StopReason.TOOL_USE -> {
                    session += response.toParam()
                    val (results, produced) = toolResults(toolUses)
                    if (produced != null) draft = produced
                    session += results
                }
                StopReason.END_TURN, StopReason.STOP_SEQUENCE, StopReason.MAX_TOKENS -> {
                    // Only a tool_use stop runs tools; a cut-off or mixed turn can't be continued.
                    if (toolUses.isNotEmpty()) return OnboardingReply.Failed("The AI's reply was cut off; try again.")
                    session += response.toParam()
                    val reply = response.content().mapNotNull { it.text().orElse(null)?.text() }
                        .joinToString("\n").trim()
                    if (reply.isEmpty() && draft == null) return OnboardingReply.Failed("The AI didn't reply; try again.")
                    return OnboardingReply.Reply(reply.ifEmpty { DRAFT_READY }, draft)
                }
                StopReason.REFUSAL -> return OnboardingReply.Failed("The AI declined to answer that; try rephrasing.")
                else -> return OnboardingReply.Failed("The AI's reply couldn't be read; try again.")
            }
        }
        return OnboardingReply.Failed("The AI took too many steps without answering; try again.")
    }

    private fun request(model: String): MessageCreateParams = MessageCreateParams.builder()
        .model(model)
        .maxTokens(AgentConfig.MAX_TOKENS)
        .systemOfTextBlockParams(
            listOf(TextBlockParam.builder().text(SYSTEM_PROMPT).cacheControl(CacheControlEphemeral.builder().build()).build())
        )
        .tools(listOf(ToolUnion.ofTool(DRAFT_TOOL)))
        .messages(session.toList())
        .build()

    private fun toolResults(toolUses: List<ToolUseBlock>): Pair<MessageParam, GoalsDraft?> {
        var draft: GoalsDraft? = null
        val blocks = toolUses.map { block ->
            val (content, isError) = if (block.name() != DRAFT_GOALS) {
                "Unknown tool ${block.name()}." to true
            } else {
                try {
                    val parsed = parseDraft(parseInput(block._input()), catalog())
                    draft = parsed.draft
                    parsed.summary to false
                } catch (e: DraftInputException) {
                    "Not drafted: ${e.message}" to true
                }
            }
            ContentBlockParam.ofToolResult(
                ToolResultBlockParam.builder().toolUseId(block.id()).content(content).isError(isError).build()
            )
        }
        return MessageParam.builder().role(MessageParam.Role.USER).contentOfBlockParams(blocks).build() to draft
    }

    private fun parseInput(input: JsonValue): Map<String, Any?>? = try {
        input.convert(object : TypeReference<Map<String, Any?>>() {})
    } catch (e: Exception) {
        null
    }

    companion object {
        const val DRAFT_GOALS = "draft_goals"
        const val MAX_TOOL_ROUNDS = 4
        const val MAX_USER_TURNS = 30
        private const val MAX_ITEMS = 12
        private const val MAX_ITEM_CHARS = 300
        private const val MAX_WHY_CHARS = 1_000
        private const val DRAFT_READY = "Here's a draft of your goals. Edit it, or tell me what to change."

        /** What the goals screen shows before the user's first message; the model is told it said this. */
        const val OPENING = "Hi! I'll help you write down what you want from your phone, so I can hold the line " +
            "for you later. To start: what does a typical day on your phone look like, and what would you " +
            "like to change?"

        internal class ParsedDraft(val draft: GoalsDraft, val summary: String)

        /** Validates a `draft_goals` input; everything in it is model output and is bounded here, not trusted. */
        internal fun parseDraft(input: Map<String, Any?>?, catalog: AppCatalog): ParsedDraft {
            if (input == null) throw DraftInputException("input must be an object")
            val goals = input.textList("goals", required = true)
            if (goals.isEmpty()) throw DraftInputException("goals must list at least one goal")
            val document = GoalsDocument(
                goals = goals,
                why = (input["why"] as? String)?.trim()?.take(MAX_WHY_CHARS)
                    ?: throw DraftInputException("why must be a string"),
                allowedApps = input.objectList("allowed_apps").map {
                    AllowedUse(it.text("app"), it.text("purpose"))
                },
                hardLimits = input.textList("hard_limits"),
                timesOfDay = input.textList("times_of_day")
            )

            val unmatched = mutableListOf<String>()
            val suggestions = input.objectList("never_blocked_suggestions").mapNotNull {
                val name = it.text("app")
                val reason = it.text("reason")
                val matches = catalog.installed.filterValues { label -> label.trim().equals(name, ignoreCase = true) }.keys
                when {
                    matches.any { pkg -> pkg in catalog.alreadyListed } -> null
                    matches.size != 1 -> null.also { unmatched += name }
                    else -> AppSuggestion(matches.single(), reason)
                }
            }.distinctBy { it.packageName }

            val mode = when (val raw = input["suggested_mode"]) {
                null -> null
                "commitment" -> OperatingMode.COMMITMENT
                "flexible" -> OperatingMode.FLEXIBLE
                else -> throw DraftInputException("suggested_mode must be \"commitment\" or \"flexible\", not \"$raw\"")
            }
            val modeReason = (input["mode_reason"] as? String)?.trim()?.take(MAX_ITEM_CHARS)?.ifEmpty { null }

            val summary = buildString {
                append("The draft is now shown to the user, who can edit it, ask you to change it, or confirm it. ")
                append("Tell them so in a sentence; don't repeat the document.")
                if (suggestions.isNotEmpty() || unmatched.isNotEmpty()) {
                    append(" Your never-blocked suggestions are matched to the apps on the phone and shown unticked for the user to decide.")
                }
            }
            return ParsedDraft(GoalsDraft(document, suggestions, unmatched.distinct(), mode, modeReason), summary)
        }

        private fun Map<String, Any?>.text(key: String): String {
            val value = (this[key] as? String)?.trim() ?: throw DraftInputException("$key must be a string")
            if (value.isEmpty()) throw DraftInputException("$key must not be empty")
            return value.take(MAX_ITEM_CHARS)
        }

        private fun Map<String, Any?>.textList(key: String, required: Boolean = false): List<String> {
            val value = this[key] ?: if (required) throw DraftInputException("$key is required") else return emptyList()
            val list = value as? List<*> ?: throw DraftInputException("$key must be an array of strings")
            return list.map { (it as? String)?.trim() ?: throw DraftInputException("$key must be an array of strings") }
                .filter { it.isNotEmpty() }
                .map { it.take(MAX_ITEM_CHARS) }
                .take(MAX_ITEMS)
        }

        private fun Map<String, Any?>.objectList(key: String): List<Map<String, Any?>> {
            val value = this[key] ?: return emptyList()
            val list = value as? List<*> ?: throw DraftInputException("$key must be an array of objects")
            return list.take(MAX_ITEMS).map { item ->
                @Suppress("UNCHECKED_CAST")
                item as? Map<String, Any?> ?: throw DraftInputException("$key must be an array of objects")
            }
        }

        internal val SYSTEM_PROMPT: String =
                """
                You are Phone Parent's setup guide. The user has just installed Phone Parent on their own phone: a self-control app that blocks every app except a short never-blocked list. Later, another AI (the gatekeeper) decides each time they ask to open a blocked app, often in a weak moment, and a monitor checks granted apps against their goals. Your job now is to help the user write the goals document the gatekeeper and the monitor will steer by.

                The app opened this chat for you with: "$OPENING"

                Interview them briefly: one question at a time, three to six questions in all, warm and plain, never preachy. Find out:
                - what they want their phone time to look like, and what they want less of;
                - why it matters to them (what they want the time back for);
                - which apps they will still need sometimes, and for what purpose;
                - hard limits: what must never be opened whatever they say in the moment;
                - rules for times of day (mornings, work hours, late evening, ...).
                Don't ask about anything they have already told you. When you know enough, call draft_goals. Write the document in the user's own voice ("I", "my"), concrete and checkable, so the gatekeeper can hold them to it: name the apps, purposes, times, and amounts. Leave out what they didn't say; never invent goals or limits for them.

                After drafting, the user may edit the draft themselves or ask you for changes. To change it, call draft_goals again with the whole revised document. If they say they edited it, start from their edited text.

                Never-blocked list: apps that are always open with no asking. Phone, Settings, and Phone Parent are already on it for good, and the phone's default messaging, camera, and maps apps are offered to the user anyway. Suggest an app for it (never_blocked_suggestions) only when the user needs it to work at any moment without asking, such as banking, an authenticator, or transit tickets. Be sparing: the gatekeeper can't protect them from an always-open app, so never suggest feeds, video, games, browsers, or social apps. You don't know which apps are installed: name an app by the name the user used for it, or by its well-known name, and the phone matches it to its installed apps. These are only suggestions; the user ticks each one or not.

                Mode (suggested_mode, optional): "commitment" keeps the setup fixed and has the gatekeeper grant only specific, time-bound needs without using this document; "flexible" has the gatekeeper steer by this document and lets the monitor nudge and re-block a granted app that drifts from its purpose. Suggest one only if the conversation makes it clear, with a one-line mode_reason.

                Reply in one to three short sentences of plain text, no markdown. You can't change any setting, grant, or block anything; if asked, say that setup's next steps cover it.
                """.trimIndent()

        private val DRAFT_TOOL: Tool = Tool.builder()
            .name(DRAFT_GOALS)
            .description(
                "Show the user a draft of their goals document, built from these fields, for them to edit, " +
                    "revise with you, or confirm. Call it again with the whole document to revise it."
            )
            .inputSchema(
                Tool.InputSchema.builder()
                    .properties(
                        Tool.InputSchema.Properties.builder()
                            .putAdditionalProperty("goals", JsonValue.from(stringArray("What they want their phone time to look like; one goal per item.")))
                            .putAdditionalProperty("why", JsonValue.from(mapOf("type" to "string", "description" to "Why it matters to them, in their words.")))
                            .putAdditionalProperty(
                                "allowed_apps",
                                JsonValue.from(
                                    objectArray(
                                        "Apps they may ask for later, each with the purpose it is fine for.",
                                        mapOf("app" to "App name as the user knows it.", "purpose" to "What it is fine to open it for.")
                                    )
                                )
                            )
                            .putAdditionalProperty("hard_limits", JsonValue.from(stringArray("What must never be granted, whatever they say later.")))
                            .putAdditionalProperty("times_of_day", JsonValue.from(stringArray("Rules for parts of the day.")))
                            .putAdditionalProperty(
                                "never_blocked_suggestions",
                                JsonValue.from(
                                    objectArray(
                                        "Optional: apps that must always be open; the user decides.",
                                        mapOf("app" to "App name, as the user called it or as it is widely known.", "reason" to "Why it must always work, in a few words.")
                                    )
                                )
                            )
                            .putAdditionalProperty(
                                "suggested_mode",
                                JsonValue.from(mapOf("type" to "string", "enum" to listOf("commitment", "flexible")))
                            )
                            .putAdditionalProperty("mode_reason", JsonValue.from(mapOf("type" to "string", "description" to "One line on why that mode.")))
                            .build()
                    )
                    .required(listOf("goals", "why", "allowed_apps", "hard_limits", "times_of_day"))
                    .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                    .build()
            )
            .build()

        private fun stringArray(description: String) =
            mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to description)

        private fun objectArray(description: String, fields: Map<String, String>) = mapOf(
            "type" to "array",
            "description" to description,
            "items" to mapOf(
                "type" to "object",
                "properties" to fields.mapValues { (_, d) -> mapOf("type" to "string", "description" to d) },
                "required" to fields.keys.toList(),
                "additionalProperties" to false
            )
        )
    }
}

/** A `draft_goals` input that can't be turned into a draft; sent back to the model as an error result. */
class DraftInputException(message: String) : Exception(message)
