package com.phoneparent.onboarding

import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.MessageCreateParams
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.MessagesClientFactory

/** The outcome of onboarding's live API-key check. */
sealed class KeyCheckResult {
    /** The provider answered a real request with this key and model. */
    data object Valid : KeyCheckResult()

    /** The provider refused the key or the model; [message] says which. Not saved. */
    data class Invalid(val message: String) : KeyCheckResult()

    /** The key couldn't be checked (offline, rate-limited, server error); it may still be fine. */
    data class Unchecked(val message: String) : KeyCheckResult()
}

/**
 * Checks an API key before onboarding saves it, with the cheapest real call: a one-word Messages
 * request to the model the negotiation will use, so a key that works but can't reach that model
 * is caught too. Any answered request counts as valid, whatever the reply (even one cut off at
 * the tiny [MAX_TOKENS]). Give it its own [MessagesClientFactory]: the shared one keeps a single
 * cached client and would close it to build one for a candidate key. Blocking.
 */
class ApiKeyChecker(private val clientFactory: MessagesClientFactory) {

    fun check(provider: AgentProvider, apiKey: String, model: String): KeyCheckResult {
        val key = apiKey.trim()
        if (key.isEmpty()) return KeyCheckResult.Invalid("Enter a key first.")
        return try {
            clientFactory.forKey(provider, key).create(
                MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(MAX_TOKENS)
                    .addUserMessage("Reply with the word ok.")
                    .build()
            )
            KeyCheckResult.Valid
        } catch (e: UnauthorizedException) {
            KeyCheckResult.Invalid("${provider.displayName} rejected this key.")
        } catch (e: PermissionDeniedException) {
            KeyCheckResult.Invalid("This key isn't allowed to use $model.")
        } catch (e: NotFoundException) {
            KeyCheckResult.Invalid("${provider.displayName} doesn't offer $model to this key.")
        } catch (e: RateLimitException) {
            KeyCheckResult.Unchecked("${provider.displayName} is rate-limiting this key right now; try again in a minute.")
        } catch (e: AnthropicServiceException) {
            KeyCheckResult.Unchecked("${provider.displayName} returned an error (${e.statusCode()}); try again shortly.")
        } catch (e: AnthropicIoException) {
            KeyCheckResult.Unchecked("Couldn't reach ${provider.displayName} (offline or timed out).")
        } catch (e: Exception) {
            KeyCheckResult.Unchecked("The check failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val MAX_TOKENS = 32L
    }
}
