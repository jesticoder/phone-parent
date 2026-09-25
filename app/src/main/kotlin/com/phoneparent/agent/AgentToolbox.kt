package com.phoneparent.agent

import com.phoneparent.monitor.GrantPurposeStore
import com.phoneparent.policy.PackageEnumerator
import com.phoneparent.policy.PolicyEngine
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One `tool_use` block from the model: [input] is null when it wasn't a JSON object. */
data class ToolCall(val id: String, val name: String, val input: Map<String, Any?>?)

/** What goes back to the model as the `tool_result` for a [ToolCall]. */
data class ToolOutcome(val content: String, val isError: Boolean = false)

/** A tool input the toolbox refuses; its message goes back to the model as an error result. */
class ToolInputException(message: String) : Exception(message)

/**
 * Executes the agent's tool calls. Every effect goes through an existing seam — grants and
 * revokes through [PolicyEngine] (so expiry re-suspension, reconciliation, and the `grants`
 * table apply exactly as for any other grant), DND through [PriorityDnd], contact allowances
 * through [ContactAllowanceStore] — and is recorded in the [GrantLog].
 *
 * The model's input is validated here whatever the schema says: unknown or never-blocked
 * packages, windows over the caps, and grants for ids that aren't active are refused with an
 * error result the model can read and correct, never partially applied.
 */
class AgentToolbox(
    private val policyEngine: PolicyEngine,
    private val packageEnumerator: PackageEnumerator,
    private val labeler: AppLabeler,
    private val dnd: PriorityDnd,
    private val contacts: ContactAllowanceStore,
    private val log: GrantLog,
    private val contextBuilder: ContextBuilder,
    private val policy: PolicyRunner,
    private val gateStatus: NotificationGateStatus = NotificationGateStatus.UNAVAILABLE,
    /** Where a grant's scrolling_expected goes, for flexible mode's monitor. */
    private val purposes: GrantPurposeStore = GrantPurposeStore.NONE,
    private val clock: () -> Instant = { Instant.now() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {

    fun execute(call: ToolCall, negotiationId: String): ToolOutcome = try {
        val input = call.input ?: throw ToolInputException("Tool input must be a JSON object")
        when (call.name) {
            AgentTools.GRANT_APPS -> grantApps(input, negotiationId)
            AgentTools.REVOKE -> revoke(input, negotiationId)
            AgentTools.ALLOW_CONTACT -> allowContact(input, negotiationId)
            AgentTools.SET_DND -> setDnd(input, negotiationId)
            AgentTools.GET_CONTEXT -> ToolOutcome(contextBuilder.situation())
            else -> throw ToolInputException("Unknown tool: ${call.name}")
        }
    } catch (e: ToolInputException) {
        ToolOutcome("Refused: ${e.message}", isError = true)
    } catch (e: DndAccessException) {
        ToolOutcome("Failed: ${e.message}", isError = true)
    } catch (e: Exception) {
        onError("Tool ${call.name} failed", e)
        ToolOutcome("Failed: the phone could not carry this out (${e.javaClass.simpleName})", isError = true)
    }

    private fun grantApps(input: Map<String, Any?>, negotiationId: String): ToolOutcome {
        val packages = input.stringList("packages").map(String::trim).filter(String::isNotEmpty).toSet()
        if (packages.isEmpty()) throw ToolInputException("packages must name at least one app")
        val minutes = input.minutes("minutes", AgentConfig.MAX_GRANT_MINUTES)
        val reason = input.text("reason")
        val scrollingExpected = when (val value = input["scrolling_expected"]) {
            null -> false
            is Boolean -> value
            else -> throw ToolInputException("scrolling_expected must be true or false")
        }

        val (batchId, expiresAt) = policy.run {
            val setup = policyEngine.setupSnapshot() ?: throw ToolInputException("First-run setup is not complete")
            val alwaysAllowed = packages.filter { it in setup.neverBlocked }
            if (alwaysAllowed.isNotEmpty()) {
                throw ToolInputException("already always available (never-blocked): ${alwaysAllowed.joinToString()}")
            }
            val unknown = packages - packageEnumerator.launchablePackages()
            if (unknown.isNotEmpty()) {
                throw ToolInputException("not an installed app: ${unknown.joinToString()}; use the listed package names")
            }
            val batchId = policyEngine.grant(packages, Duration.ofMinutes(minutes), reason)
            try {
                purposes.save(batchId, scrollingExpected)
            } catch (e: Exception) {
                // The grant stands; the monitor just treats it as not expecting scrolling (the stricter default).
                onError("Saving the grant's scrolling_expected failed", e)
            }
            val expiresAt = policyEngine.activeGrantsSnapshot().firstOrNull { it.batchId == batchId }?.expiresAt
            batchId to (expiresAt ?: clock().plus(Duration.ofMinutes(minutes)))
        }

        val apps = packages.map(labeler::label).sorted().joinToString(", ")
        log.append(
            LogEntry(
                clock(), negotiationId, LogKind.GRANTED,
                "$apps for $minutes min (reason: $reason${if (scrollingExpected) "; scrolling expected" else ""})", batchId
            )
        )
        return ToolOutcome("Granted $apps for $minutes min, until ${formatTime(expiresAt)}. grant_id=$batchId")
    }

    private fun revoke(input: Map<String, Any?>, negotiationId: String): ToolOutcome {
        val grantId = input.text("grant_id")
        val packages = policy.run {
            val rows = policyEngine.activeGrantsSnapshot().filter { it.batchId == grantId }
            if (rows.isEmpty()) throw ToolInputException("no active grant with grant_id=$grantId")
            policyEngine.revoke(grantId)
            rows.map { it.packageName }
        }
        val apps = packages.map(labeler::label).sorted().joinToString(", ")
        log.append(LogEntry(clock(), negotiationId, LogKind.REVOKED, apps, grantId))
        return ToolOutcome("Revoked grant $grantId; $apps blocked again.")
    }

    private fun allowContact(input: Map<String, Any?>, negotiationId: String): ToolOutcome {
        val name = input.text("contact_name")
        val minutes = input.minutes("minutes", AgentConfig.MAX_CONTACT_MINUTES)
        val reason = input.text("reason")
        val now = clock()
        val expiresAt = now.plus(Duration.ofMinutes(minutes))

        contacts.add(ContactAllowance(name, reason, now, expiresAt))
        val dndEffect = dnd.letContactsThrough()
        val gateEffect = if (gateStatus.available()) {
            "The contact gate will hold non-priority notifications and let $name through until then."
        } else {
            "The contact gate is off (notification access not granted in Settings), so everyone else is not held back — tell the user."
        }
        log.append(
            LogEntry(now, negotiationId, LogKind.CONTACT_ALLOWED, "$name for $minutes min (reason: $reason)")
        )
        return ToolOutcome(
            "Recorded: $name may reach the user until ${formatTime(expiresAt)}. $dndEffect $gateEffect"
        )
    }

    private fun setDnd(input: Map<String, Any?>, negotiationId: String): ToolOutcome {
        val modeValue = input.text("mode")
        val mode = DndMode.fromTool(modeValue) ?: throw ToolInputException("unknown mode: $modeValue")
        val sendersValue = input["priority_senders"]?.let { it as? String ?: throw ToolInputException("priority_senders must be a string") }
        val senders = sendersValue?.let {
            PrioritySenders.fromTool(it) ?: throw ToolInputException("unknown priority_senders: $it")
        } ?: PrioritySenders.STARRED

        dnd.set(mode, senders)
        val description = if (mode == DndMode.PRIORITY) "priority (senders: ${senders.toolValue})" else mode.toolValue
        log.append(LogEntry(clock(), negotiationId, LogKind.DND_SET, description))
        return ToolOutcome("Do Not Disturb is now $description.")
    }

    private fun formatTime(at: Instant): String = at.atZone(zone()).format(TIME)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        const val MAX_TEXT = 200

        fun Map<String, Any?>.text(key: String): String {
            val value = this[key] as? String ?: throw ToolInputException("$key must be a string")
            val trimmed = value.trim()
            if (trimmed.isEmpty()) throw ToolInputException("$key must not be empty")
            return trimmed.take(MAX_TEXT)
        }

        fun Map<String, Any?>.stringList(key: String): List<String> {
            val value = this[key] as? List<*> ?: throw ToolInputException("$key must be an array of strings")
            return value.map { it as? String ?: throw ToolInputException("$key must be an array of strings") }
        }

        fun Map<String, Any?>.minutes(key: String, max: Long): Long {
            val value = this[key]
            val minutes = when (value) {
                is Int, is Long -> (value as Number).toLong()
                is Number -> value.toDouble().takeIf { it == Math.floor(it) }?.toLong()
                else -> null
            } ?: throw ToolInputException("$key must be a whole number of minutes")
            if (minutes < 1 || minutes > max) throw ToolInputException("$key must be between 1 and $max")
            return minutes
        }
    }
}
