package com.phoneparent.agent

import java.time.Duration

/** Fixed parameters of the negotiation agent. */
object AgentConfig {
    /**
     * The default negotiation model (Anthropic direct); the owner can pick another at runtime
     * ([AgentSettings], on the adb-only debug screen). Sonnet 5 per PLAN.md's cost analysis; Opus is kept for
     * a later weekly-review path, not this call path. Deliberately a cloud model: small local
     * models are too agreeable when the user is the adversary.
     */
    const val MODEL = "claude-sonnet-5"

    /** Replies are short, but adaptive thinking spends from the same budget; don't lowball it. */
    const val MAX_TOKENS = 16_000L

    /** Hard ceiling on one grant's window, enforced in code whatever the model asks for. */
    const val MAX_GRANT_MINUTES = 180L

    /** Hard ceiling on one contact allowance's window. */
    const val MAX_CONTACT_MINUTES = 240L

    /** Model round-trips allowed per user message before the loop gives up. */
    const val MAX_TOOL_ROUNDS = 8

    val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(90)
    const val MAX_RETRIES = 2

    /** A follow-up message within this window continues the same conversation. */
    val SESSION_IDLE: Duration = Duration.ofMinutes(10)

    /** Longest conversation kept before starting fresh (the log still carries memory across). */
    const val MAX_SESSION_MESSAGES = 24

    /** How much of the grant/claim log is sent as memory with each request. */
    val LOG_WINDOW: Duration = Duration.ofDays(7)
    const val LOG_ENTRIES = 40
}
