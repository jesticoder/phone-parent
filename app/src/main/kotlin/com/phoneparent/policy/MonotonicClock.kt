package com.phoneparent.policy

import java.time.Instant

/** A wall-clock reading paired with the monotonic elapsed-realtime reading taken at the same
 *  instant, so a later reading can tell whether real time has actually advanced. */
data class ClockAnchor(val effectiveNow: Instant, val elapsedRealtimeMillis: Long)

/** Seam over the one persisted value [MonotonicClock] needs, so it stays unit-testable with
 *  plain JUnit the same way every other PolicyEngine dependency does. */
interface ClockAnchorStore {
    fun load(): ClockAnchor?
    fun save(anchor: ClockAnchor)
}

/**
 * Wraps [wallClock] (`Instant.now()`) so it can never be observed going backward, closing the
 * clock-rollback hole deferred from the phase-2 review: expiry is wall-clock based
 * (`Grant.isActiveAt`, `AlarmManagerExpiryScheduler`'s RTC_WAKEUP alarms), so winding the system
 * clock back defers both the alarm and every reconciliation check, extending a grant indefinitely
 * with no signal. `SystemClock.elapsedRealtime()` can't be wound back by the user (it isn't tied
 * to the wall clock at all), so it's the cross-check: [now] is the later of the raw wall-clock
 * reading and "the last known-good time plus however much elapsed-realtime has genuinely ticked
 * since then" — a jump backward in the wall clock can only ever be caught up to, never trusted
 * outright, so a grant can end early against the persisted anchor but is never extended by one.
 *
 * Callers get this as their `clock: () -> Instant` (see PhoneParentApplication) — nothing else
 * in PolicyEngine or Grant needs to change, since every expiry check already funnels through
 * that one lambda. `AlarmManagerExpiryScheduler` takes the same lambda and arms on elapsed
 * realtime relative to it, so the alarm isn't deferred by a rollback either.
 *
 * Reboots reset `elapsedRealtime()` to (near) zero, so a negative delta against the stored anchor
 * means a reboot happened since the last reading, not that time ran backward: the elapsed side of
 * the cross-check can't be trusted across that gap, so [now] falls back to holding at the last
 * known-good reading (never advancing on elapsed-realtime alone, never regressing on the wall
 * clock alone) until the next call re-establishes a fresh anchor in the new boot session.
 */
class MonotonicClock(
    private val wallClock: () -> Instant,
    private val elapsedRealtimeMillis: () -> Long,
    private val anchorStore: ClockAnchorStore
) {
    fun now(): Instant {
        val rawNow = wallClock()
        val nowElapsed = elapsedRealtimeMillis()
        val anchor = anchorStore.load()

        val floor = anchor?.let {
            val elapsedDelta = nowElapsed - it.elapsedRealtimeMillis
            if (elapsedDelta >= 0) it.effectiveNow.plusMillis(elapsedDelta) else it.effectiveNow
        }

        val effectiveNow = if (floor == null || rawNow.isAfter(floor)) rawNow else floor
        anchorStore.save(ClockAnchor(effectiveNow, nowElapsed))
        return effectiveNow
    }
}
