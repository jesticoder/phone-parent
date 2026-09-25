package com.phoneparent.agent

import com.anthropic.core.JsonValue
import com.anthropic.models.messages.Tool

/**
 * The five tools the negotiation agent can call, as Messages API tool definitions. The schemas
 * describe the limits, but [AgentToolbox] enforces every one of them itself: tool input is
 * model output shaped by an adversarial user, never trusted.
 */
object AgentTools {
    const val GRANT_APPS = "grant_apps"
    const val REVOKE = "revoke"
    const val ALLOW_CONTACT = "allow_contact"
    const val SET_DND = "set_dnd"
    const val GET_CONTEXT = "get_context"

    /** In a fixed order, so the tools prefix of every request is byte-identical and cacheable. */
    val all: List<Tool> = listOf(
        tool(
            GRANT_APPS,
            "Unblock one or more blocked apps for a limited number of minutes. They are re-blocked " +
                "automatically when the time is up. Use package names exactly as listed under " +
                "\"Blocked apps you can grant\". Grants are logged with the reason and shown to you in later requests.",
            properties = mapOf(
                "packages" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to "string"),
                    "description" to "Package names to unblock, e.g. [\"com.spotify.music\"]."
                ),
                "minutes" to mapOf(
                    "type" to "integer",
                    "description" to "How long the grant lasts, 1 to ${AgentConfig.MAX_GRANT_MINUTES}."
                ),
                "reason" to mapOf(
                    "type" to "string",
                    "description" to "The user's stated need, in a few words, as you understood it."
                ),
                "scrolling_expected" to mapOf(
                    "type" to "boolean",
                    "description" to "Flexible mode's monitor treats a long run of scrolling as drift from the " +
                        "purpose. Set true when the purpose itself involves scrolling (reading, browsing, looking " +
                        "through photos). Defaults to false."
                )
            ),
            required = listOf("packages", "minutes", "reason")
        ),
        tool(
            REVOKE,
            "End an active grant early, re-blocking its apps now. Use the grant_id shown under \"Active grants\".",
            properties = mapOf(
                "grant_id" to mapOf("type" to "string", "description" to "The grant_id of the active grant to end.")
            ),
            required = listOf("grant_id")
        ),
        tool(
            ALLOW_CONTACT,
            "Let a specific person reach the user for a limited time while everything else stays quiet, " +
                "e.g. when the user is waiting for a text from them. Records the allowance and, if Do Not Disturb " +
                "is in priority mode, widens priority senders so contacts can get through.",
            properties = mapOf(
                "contact_name" to mapOf("type" to "string", "description" to "The person's name as the user said it."),
                "minutes" to mapOf(
                    "type" to "integer",
                    "description" to "How long they may get through, 1 to ${AgentConfig.MAX_CONTACT_MINUTES}."
                ),
                "reason" to mapOf("type" to "string", "description" to "Why, in a few words.")
            ),
            required = listOf("contact_name", "minutes", "reason")
        ),
        tool(
            SET_DND,
            "Set Do Not Disturb. \"priority\" silences everything except alarms and calls/messages from " +
                "priority senders; \"alarms_only\" lets only alarms through; \"total_silence\" blocks everything; " +
                "\"off\" turns Do Not Disturb off.",
            properties = mapOf(
                "mode" to mapOf(
                    "type" to "string",
                    "enum" to DndMode.entries.map { it.toolValue }
                ),
                "priority_senders" to mapOf(
                    "type" to "string",
                    "enum" to PrioritySenders.entries.map { it.toolValue },
                    "description" to "Who counts as a priority sender in \"priority\" mode. Defaults to \"starred\"."
                )
            ),
            required = listOf("mode")
        ),
        tool(
            GET_CONTEXT,
            "Read the current situation again: local time, active grants, today's app usage and unlocks, " +
                "recent requests, Do Not Disturb state, allowed contacts, grantable apps, and the recent grant/claim " +
                "log. The same summary is already in your instructions; call this to see the effect of your own tool calls.",
            properties = emptyMap(),
            required = emptyList()
        )
    )

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, Map<String, Any>>,
        required: List<String>
    ): Tool = Tool.builder()
        .name(name)
        .description(description)
        .inputSchema(
            Tool.InputSchema.builder()
                .properties(
                    Tool.InputSchema.Properties.builder().apply {
                        properties.forEach { (key, schema) -> putAdditionalProperty(key, JsonValue.from(schema)) }
                    }.build()
                )
                .required(required)
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build()
        )
        .build()
}
