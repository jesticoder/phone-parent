package com.phoneparent.agent

import java.time.Duration
import java.time.Instant

/** The gate's verdict for one posted notification: let it stand, or snooze it into the next batch. */
sealed interface GateOutcome {
    data object LetThrough : GateOutcome

    /** Snooze the notification for [delayMs]; it re-posts (and is then let through) at batch time. */
    data class Hold(val delayMs: Long) : GateOutcome
}

/**
 * The stateful half of the ContactGate, kept behind a plain seam so it is unit-testable without a
 * device. [ContactGateService] feeds it each posted notification and carries out the [GateOutcome]
 * with the framework (`snoozeNotification`). All expiry lives in [ContactAllowanceStore.active]:
 * this never times allowances itself, it just asks who is allowed through *now*.
 *
 * Batching: held notifications are snoozed to a shared [batchReleaseAt]. Everything held during one
 * quiet stretch re-posts together — that is the batch. When the batch drains, the next hold starts
 * a fresh window. Because a held notification's own re-post is recognised (its key is in [held]) and
 * let through, an allowance expiring mid-hold never strands it: the snoozed notifications still
 * arrive at batch time; only *new* holds stop once the allowance is gone. A key only counts as that
 * re-post within [RELEASE_TOLERANCE] of its release: an app can cancel a snoozed notification
 * without the listener ever hearing of it, and that stale key must not let a later fresh post of the
 * same key through. A re-post that arrives late is simply held for another batch — delayed, not lost.
 */
class NotificationGate(
    private val contacts: ContactAllowanceStore,
    private val selfPackage: String,
    private val clock: () -> Instant = { Instant.now() },
    private val batchInterval: Duration = DEFAULT_BATCH_INTERVAL,
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    private val held = mutableMapOf<String, Instant>()
    private var batchReleaseAt: Instant? = null

    @Synchronized
    fun evaluate(notification: PostedNotification): GateOutcome {
        val now = clock()

        held.values.removeAll { now.isAfter(it.plus(RELEASE_TOLERANCE)) }
        val heldUntil = held.remove(notification.key)
        if (held.isEmpty()) batchReleaseAt = null

        // A notification we snoozed has re-posted at batch time: release it, don't re-hold.
        if (heldUntil != null && !now.isBefore(heldUntil.minus(RELEASE_TOLERANCE))) {
            return GateOutcome.LetThrough
        }

        // Fail open on an unreadable store: never silence more than the policy asked for.
        val allowances = try {
            contacts.active(now)
        } catch (e: Exception) {
            onError("Reading contact allowances failed; letting the notification through", e)
            return GateOutcome.LetThrough
        }

        return when (ContactGateDecider.decide(notification, allowances, selfPackage)) {
            GateAction.LET_THROUGH -> GateOutcome.LetThrough
            GateAction.HOLD -> {
                val releaseAt = batchReleaseAt?.takeIf { it.isAfter(now) } ?: now.plus(batchInterval)
                batchReleaseAt = releaseAt
                held[notification.key] = releaseAt
                GateOutcome.Hold(Duration.between(now, releaseAt).toMillis())
            }
        }
    }

    /**
     * Drop tracking for a notification removed for any reason other than our own snooze (the user
     * dismissed it, or the app cancelled it). Called so [held] can't grow without bound; a snooze
     * removal must be ignored, or the re-post would be treated as fresh and held forever.
     */
    @Synchronized
    fun forget(key: String) {
        if (held.remove(key) != null && held.isEmpty()) batchReleaseAt = null
    }

    companion object {
        /** How long held notifications wait before the batch is delivered. */
        val DEFAULT_BATCH_INTERVAL: Duration = Duration.ofMinutes(15)

        /** How far from its release instant a held key's re-post is still accepted as the batch. */
        val RELEASE_TOLERANCE: Duration = Duration.ofMinutes(1)
    }
}
