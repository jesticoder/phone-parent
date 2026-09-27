package com.phoneparent.agent

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import java.time.Duration

/** The one Messages API call the agent makes; a seam so the loop is testable offline. */
fun interface MessagesClient {
    fun create(params: MessageCreateParams): Message
}

/**
 * Builds a [MessagesClient] for a provider and its API key; both are read per negotiation, so a
 * changed provider or key applies at once.
 */
fun interface MessagesClientFactory {
    fun forKey(provider: AgentProvider, apiKey: String): MessagesClient
}

/**
 * The Anthropic Java SDK over OkHttp, for either provider: Anthropic direct with `x-api-key`, or
 * OpenRouter's Anthropic-compatible endpoint with the key as a bearer token (`authToken`), as
 * OpenRouter requires. [baseUrlFor] is only overridden by tests, which point it at a local mock
 * server (with a short [timeout] and no [maxRetries]).
 */
class AnthropicMessagesClientFactory(
    private val baseUrlFor: (AgentProvider) -> String = AgentProvider::baseUrl,
    private val timeout: Duration = AgentConfig.REQUEST_TIMEOUT,
    private val maxRetries: Int = AgentConfig.MAX_RETRIES
) : MessagesClientFactory {

    private data class CacheKey(val provider: AgentProvider, val baseUrl: String, val apiKey: String)

    @Volatile private var cached: Pair<CacheKey, AnthropicClient>? = null

    override fun forKey(provider: AgentProvider, apiKey: String): MessagesClient {
        val key = CacheKey(provider, baseUrlFor(provider), apiKey)
        val client = cached?.takeIf { it.first == key }?.second ?: synchronized(this) {
            cached?.takeIf { it.first == key }?.second ?: build(key).also {
                cached?.second?.close()
                cached = key to it
            }
        }
        return MessagesClient { params -> client.messages().create(params) }
    }

    private fun build(key: CacheKey): AnthropicClient = AnthropicOkHttpClient.builder()
        .apply {
            when (key.provider) {
                AgentProvider.ANTHROPIC -> apiKey(key.apiKey)
                AgentProvider.OPENROUTER -> authToken(key.apiKey)
            }
        }
        .baseUrl(key.baseUrl)
        .timeout(timeout)
        .maxRetries(maxRetries)
        .build()
}
