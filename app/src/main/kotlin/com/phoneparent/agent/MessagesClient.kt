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

/** Builds a [MessagesClient] for an API key; the key is read per negotiation so a changed key applies at once. */
fun interface MessagesClientFactory {
    fun forKey(apiKey: String): MessagesClient
}

/**
 * The Anthropic Java SDK over OkHttp. [baseUrlOverride] is only overridden by tests, which point it at
 * a local mock server (with a short [timeout] and no [maxRetries]).
 */
class AnthropicMessagesClientFactory(
    private val baseUrlOverride: String? = null,
    private val timeout: Duration = AgentConfig.REQUEST_TIMEOUT,
    private val maxRetries: Int = AgentConfig.MAX_RETRIES
) : MessagesClientFactory {

    @Volatile private var cached: Pair<String, AnthropicClient>? = null

    override fun forKey(apiKey: String): MessagesClient {
        val client = cached?.takeIf { it.first == apiKey }?.second ?: synchronized(this) {
            cached?.takeIf { it.first == apiKey }?.second ?: build(apiKey).also {
                cached?.second?.close()
                cached = apiKey to it
            }
        }
        return MessagesClient { params -> client.messages().create(params) }
    }

    private fun build(apiKey: String): AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(timeout)
        .maxRetries(maxRetries)
        .apply { baseUrlOverride?.let { baseUrl(it) } }
        .build()
}
