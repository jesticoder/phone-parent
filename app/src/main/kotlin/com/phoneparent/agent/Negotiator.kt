package com.phoneparent.agent

import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUnion
import com.anthropic.models.messages.ToolUseBlock
import com.fasterxml.jackson.core.type.TypeReference
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** How one user message ended. */
sealed class NegotiationResult {
    /** The agent's final reply; any tools it called have already taken effect. */
    data class Reply(val text: String) : NegotiationResult()

    /** The negotiation couldn't finish; [message] is shown to the user. Tools that ran before still stand. */
    data class Failed(val message: String) : NegotiationResult()
}

/**
 * The Claude API tool-use loop (PLAN.md phase 4): sends the user's message with the
 * [ContextBuilder]'s system prompt and the [AgentTools], executes each `tool_use` through the
 * [AgentToolbox], feeds every result back in one user message, and repeats until the model
 * ends its turn with a reply — or [maxToolRounds] round-trips pass, whichever is first.
 *
 * Nothing here can make access outlive its window: grants are made through PolicyEngine and are
 * time-boxed and logged there and in the [GrantLog] the moment a tool runs, so a network failure
 * or a crash mid-loop leaves only already-bounded grants behind. Offline or on an API error the
 * loop just fails; the stored never-blocked list keeps working without it.
 *
 * Follow-up messages within [AgentConfig.SESSION_IDLE] continue the same conversation, so the
 * agent can ask "what's it for?" and read the answer. Blocking; call from the agent thread,
 * never the main thread or the policy executor (the toolbox waits on the latter).
 */
class Negotiator(
    private val clientFactory: MessagesClientFactory,
    private val apiKeys: ApiKeyStore,
    private val contextBuilder: ContextBuilder,
    private val toolbox: AgentToolbox,
    private val log: GrantLog,
    private val clock: () -> Instant = { Instant.now() },
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    private val maxToolRounds: Int = AgentConfig.MAX_TOOL_ROUNDS,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {

    private val session = mutableListOf<MessageParam>()
    private var lastActivity: Instant? = null

    /** Forgets the current conversation; the grant/claim log is untouched. */
    @Synchronized
    fun resetConversation() {
        session.clear()
        lastActivity = null
    }

    @Synchronized
    fun negotiate(userText: String): NegotiationResult {
        val text = userText.trim()
        if (text.isEmpty()) return NegotiationResult.Failed("Type what you need.")
        val apiKey = apiKeys.get()
            ?: return NegotiationResult.Failed("No Claude API key is set, so the agent can't be asked.")

        val negotiationId = newId()
        val now = clock()
        val idleSince = lastActivity
        if (idleSince == null || Duration.between(idleSince, now) > AgentConfig.SESSION_IDLE ||
            session.size >= AgentConfig.MAX_SESSION_MESSAGES
        ) {
            session.clear()
        }
        lastActivity = now
        log.append(LogEntry(now, negotiationId, LogKind.CLAIM, "\"${text.take(MAX_LOGGED_CLAIM)}\""))

        val result = try {
            runLoop(clientFactory.forKey(apiKey), text, negotiationId)
        } catch (e: UnauthorizedException) {
            fail(e, "The Claude API key was rejected.")
        } catch (e: PermissionDeniedException) {
            fail(e, "The Claude API key isn't allowed to use ${AgentConfig.MODEL}.")
        } catch (e: RateLimitException) {
            fail(e, "The agent is rate-limited right now; try again in a minute.")
        } catch (e: AnthropicServiceException) {
            fail(e, "The Claude API returned an error (${e.statusCode()}); try again shortly.")
        } catch (e: AnthropicIoException) {
            fail(e, "Couldn't reach the agent (offline or timed out). Your never-blocked apps still work.")
        } catch (e: AnthropicException) {
            fail(e, "The agent's reply couldn't be read; try again.")
        } catch (e: SetupIncompleteException) {
            fail(e, "The agent isn't available until first-run setup is complete.")
        } catch (e: Exception) {
            // E.g. an unreadable policy store while building the context: still end cleanly and logged.
            fail(e, "Something went wrong asking the agent; try again.")
        }

        when (result) {
            is NegotiationResult.Reply -> log.append(LogEntry(clock(), negotiationId, LogKind.REPLY, result.text))
            is NegotiationResult.Failed -> {
                // A half-finished exchange (a tool_use with no result) can't be continued; start over.
                session.clear()
                log.append(LogEntry(clock(), negotiationId, LogKind.FAILED, result.message))
            }
        }
        return result
    }

    private fun fail(e: Exception, message: String): NegotiationResult.Failed {
        onError("Negotiation failed: $message", e)
        return NegotiationResult.Failed(message)
    }

    private fun runLoop(client: MessagesClient, text: String, negotiationId: String): NegotiationResult {
        session += MessageParam.builder().role(MessageParam.Role.USER).content(text).build()

        repeat(maxToolRounds) {
            val prompt = contextBuilder.build()
            val response = client.create(request(prompt))
            val stopReason = response.stopReason().orElse(null)
            val toolUses = response.content().mapNotNull { it.toolUse().orElse(null) }

            when (stopReason) {
                StopReason.TOOL_USE -> {
                    session += response.toParam()
                    session += toolResults(toolUses, negotiationId)
                }
                StopReason.REFUSAL ->
                    // Never run tools from a refused turn: a refusal can cut a tool_use off mid-input.
                    return NegotiationResult.Failed("The agent declined to handle that request.")
                StopReason.MAX_TOKENS -> {
                    if (toolUses.isNotEmpty()) {
                        // A tool_use truncated by max_tokens can parse as a valid-looking partial input.
                        return NegotiationResult.Failed("The agent's answer was cut off; try again.")
                    }
                    session += response.toParam()
                    return reply(response)
                }
                else -> {
                    session += response.toParam()
                    return reply(response)
                }
            }
        }
        return NegotiationResult.Failed("The agent took too many steps without answering; try again.")
    }

    private fun request(prompt: AgentPrompt): MessageCreateParams = MessageCreateParams.builder()
        .model(AgentConfig.MODEL)
        .maxTokens(AgentConfig.MAX_TOKENS)
        // Adaptive thinking is Sonnet 5's default when `thinking` is omitted.
        .systemOfTextBlockParams(
            listOf(
                TextBlockParam.builder()
                    .text(prompt.profile)
                    // Tools + profile are identical on every call: cache them, at a tenth of the price.
                    .cacheControl(CacheControlEphemeral.builder().build())
                    .build(),
                TextBlockParam.builder().text(prompt.situation).build()
            )
        )
        .tools(AgentTools.all.map(ToolUnion::ofTool))
        .messages(session.toList())
        .build()

    private fun toolResults(toolUses: List<ToolUseBlock>, negotiationId: String): MessageParam {
        // Every result goes back in a single user message, in call order.
        val results = toolUses.map { block ->
            val outcome = toolbox.execute(ToolCall(block.id(), block.name(), parseInput(block._input())), negotiationId)
            ContentBlockParam.ofToolResult(
                ToolResultBlockParam.builder()
                    .toolUseId(block.id())
                    .content(outcome.content)
                    .isError(outcome.isError)
                    .build()
            )
        }
        return MessageParam.builder().role(MessageParam.Role.USER).contentOfBlockParams(results).build()
    }

    private fun parseInput(input: JsonValue): Map<String, Any?>? = try {
        input.convert(object : TypeReference<Map<String, Any?>>() {})
    } catch (e: Exception) {
        null
    }

    private fun reply(response: Message): NegotiationResult {
        val text = response.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("\n").trim()
        return if (text.isEmpty()) {
            NegotiationResult.Failed("The agent didn't reply; try again.")
        } else {
            NegotiationResult.Reply(text)
        }
    }

    private companion object {
        const val MAX_LOGGED_CLAIM = 500
    }
}
