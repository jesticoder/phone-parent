package com.phoneparent.monitor

import java.time.Duration
import java.time.Instant

/** Why the monitor thinks a granted app has drifted from its purpose. */
enum class DriftCause {
    /** A sustained run of active scrolling in a granted app. */
    SCROLLING,

    /** Passive dwell, and the vision check judged the screen off the user's goals and the grant's purpose. */
    OFF_GOAL
}

/** A drift verdict: nudged at [detectedAt], re-blocked at [reblockAt] unless an appeal settles it first. */
data class Drift(
    val app: MonitoredApp,
    val cause: DriftCause,
    val detectedAt: Instant,
    val reblockAt: Instant,
    /** For [DriftCause.OFF_GOAL], the vision check's coarse activity label (never a description). */
    val activity: String? = null
)

/** What the vision check made of one screenshot. */
enum class VisionVerdict { ON_GOAL, OFF_GOAL, UNSURE }

data class VisionResult(val verdict: VisionVerdict, val activity: String? = null)

/** An effect [DriftMonitor] asks its host (the accessibility service) to carry out. */
sealed interface MonitorAction {
    /** Show the soft nudge for [drift] and log it; the re-block follows after the grace window. */
    data class Nudge(val drift: Drift) : MonitorAction

    /** The grace window ran out: re-block [drift]'s app through the policy engine and log it. */
    data class Reblock(val drift: Drift) : MonitorAction

    /** A pending drift ended without a re-block (its grant ended on its own); take the nudge down. */
    data class Dismiss(val packageName: String) : MonitorAction

    /** Take a screenshot of [app] (still in the foreground) and ask the vision check about it. */
    data class CheckVision(val app: MonitoredApp, val goals: String?) : MonitorAction
}

/**
 * Flexible mode's drift detector: the pure, device-free state machine between the accessibility
 * service's raw signals and the [MonitorAction]s it carries out. Unit-tested without a device.
 *
 * - Only apps in the current [MonitorScope] are watched; everything else is only used to notice
 *   the user has left a monitored app.
 * - A run of [InteractionState.ACTIVE_SCROLLING] lasting [MonitorConfig.scrollingDriftAfter] is
 *   drift, caught on-device with no vision call.
 * - [InteractionState.PASSIVE_DWELL] is the ambiguous case: it asks for a vision check, at most one
 *   in flight and at most one per app per [MonitorConfig.visionCadence]. An off-goal verdict is drift.
 * - Drift is never a hard yank: [MonitorAction.Nudge] first, then [MonitorAction.Reblock] once
 *   [MonitorConfig.nudgeGrace] has passed. An appeal ([holdForAppeal]) holds the re-block while the
 *   user asks the agent; if the agent answered ([resolveAppeal]), its decision stands — it revokes
 *   with its own tool or leaves the grant, and that cause is not flagged again for that grant.
 *
 * All methods are synchronized: the service drives it from its worker thread, the launcher's
 * appeal from another.
 */
class DriftMonitor(private val config: MonitorConfig = MonitorConfig.DEFAULT) {

    private class Pending(val drift: Drift, var heldUntil: Instant? = null)

    private val classifier = InteractionClassifier(config)
    private var scope = MonitorScope.EMPTY
    private var transientPackages: Set<String> = emptySet()
    private var overlayPackages: Set<String> = emptySet()
    private var covered = false
    private var scrollingSince: Instant? = null
    private var visionInFlight: String? = null
    private val lastVisionAt = mutableMapOf<String, Instant>()
    private val pending = mutableMapOf<String, Pending>()
    private val exemptions = mutableMapOf<String, MutableSet<DriftCause>>()

    /**
     * Packages whose events say nothing about the foreground app (system UI, keyboards). An event
     * from one of [overlays] (the notification shade, volume panel) marks the app as covered: no
     * screenshot is taken until the next event from an app, or until the foreground is left. There
     * is no telling when the shade closes, so vision stays paused until then; scrolling and typing
     * detection carry on.
     */
    @Synchronized
    fun setTransientPackages(packages: Set<String>, overlays: Set<String> = emptySet()) {
        transientPackages = packages + overlays
        overlayPackages = overlays
    }

    /** The app the user is in, as far as the event stream shows. */
    @Synchronized
    fun foregroundPackage(): String? = classifier.packageName

    /** Whether [packageName] is still the uncovered foreground app in passive dwell at [now], e.g. when its screenshot arrives. */
    @Synchronized
    fun isDwellingIn(packageName: String, now: Instant): Boolean =
        !covered && classifier.packageName == packageName && classifier.classify(now) == InteractionState.PASSIVE_DWELL

    /** True while anything time-based can still happen: a monitored app exists or a drift is pending. */
    @Synchronized
    fun needsTicking(): Boolean = !scope.isEmpty || pending.isNotEmpty()

    @Synchronized
    fun currentScope(): MonitorScope = scope

    /** Replaces the monitored set. A pending drift whose grant has ended is dropped ([MonitorAction.Dismiss]). */
    @Synchronized
    fun updateScope(newScope: MonitorScope): List<MonitorAction> {
        scope = newScope
        val liveBatches = newScope.apps.values.flatMapTo(mutableSetOf()) { it.batchIds }
        exemptions.keys.retainAll(liveBatches)
        lastVisionAt.keys.retainAll(newScope.apps.keys)
        if (visionInFlight !in newScope.apps) visionInFlight = null
        val ended = pending.filter { (pkg, p) ->
            val app = newScope.apps[pkg]
            app == null || app.batchIds.none { it in p.drift.app.batchIds }
        }.keys
        ended.forEach(pending::remove)
        return ended.map { MonitorAction.Dismiss(it) }
    }

    @Synchronized
    fun onEvent(event: InteractionEvent): List<MonitorAction> {
        if (event.packageName in transientPackages) {
            if (event.packageName in overlayPackages) covered = true
            return emptyList()
        }
        covered = false
        if (event.packageName != classifier.packageName) scrollingSince = null
        classifier.record(event)
        return evaluate(event.at)
    }

    /** Re-evaluates time-based rules (passive dwell, grace windows) at [now]. */
    @Synchronized
    fun tick(now: Instant): List<MonitorAction> = evaluate(now)

    /** The screen went off or locked: nothing is in the foreground until the next event. */
    @Synchronized
    fun leaveForeground() {
        classifier.reset()
        scrollingSince = null
        covered = false
    }

    @Synchronized
    fun onVisionResult(packageName: String, result: VisionResult, now: Instant): List<MonitorAction> {
        if (visionInFlight == packageName) visionInFlight = null
        if (result.verdict != VisionVerdict.OFF_GOAL) return emptyList()
        val app = scope.apps[packageName] ?: return emptyList()
        return listOfNotNull(flag(app, DriftCause.OFF_GOAL, now, result.activity))
    }

    /** The vision check couldn't run or answer; the cadence still spaces out the next try. */
    @Synchronized
    fun onVisionFailed(packageName: String) {
        if (visionInFlight == packageName) visionInFlight = null
    }

    /** Whether [packageName]'s drift is held for an appeal at [now]; only then does an appeal still count. */
    @Synchronized
    fun isHeldForAppeal(packageName: String, now: Instant): Boolean =
        pending[packageName]?.heldUntil?.let { now.isBefore(it) } == true

    /** The user tapped Appeal on [packageName]'s nudge: hold its re-block while they ask the agent. */
    @Synchronized
    fun holdForAppeal(packageName: String, now: Instant): Drift? {
        val p = pending[packageName] ?: return null
        p.heldUntil = now.plus(config.appealHold)
        return p.drift
    }

    /**
     * The appeal for [packageName] ended; only a drift still held by [holdForAppeal] is settled. If
     * [agentAnswered], the agent has decided with its own tools (revoked, or left the grant
     * standing), so the pending re-block is dropped and the same cause isn't flagged again for that
     * grant. Otherwise (offline, API error) the hold is released
     * and the re-block goes ahead on schedule: an appeal that couldn't be heard fails shut.
     */
    @Synchronized
    fun resolveAppeal(packageName: String, agentAnswered: Boolean) {
        val p = pending[packageName]?.takeIf { it.heldUntil != null } ?: return
        if (!agentAnswered) {
            p.heldUntil = null
            return
        }
        pending.remove(packageName)
        p.drift.app.batchIds.forEach { exemptions.getOrPut(it) { mutableSetOf() } += p.drift.cause }
    }

    /** Takes every pending drift out, e.g. to re-block them at once when the service is being shut off. */
    @Synchronized
    fun drainPending(): List<Drift> {
        val drifts = pending.values.map { it.drift }
        pending.clear()
        return drifts
    }

    private fun evaluate(now: Instant): List<MonitorAction> {
        val actions = mutableListOf<MonitorAction>()
        val app = classifier.packageName?.let { scope.apps[it] }
        when (if (app == null) null else classifier.classify(now)) {
            InteractionState.ACTIVE_SCROLLING -> {
                val since = scrollingSince ?: now.also { scrollingSince = it }
                if (Duration.between(since, now) >= config.scrollingDriftAfter) {
                    flag(app!!, DriftCause.SCROLLING, now, null)?.let(actions::add)
                }
            }
            InteractionState.PASSIVE_DWELL -> {
                scrollingSince = null
                if (!covered && visionDue(app!!, now)) {
                    visionInFlight = app.packageName
                    lastVisionAt[app.packageName] = now
                    actions += MonitorAction.CheckVision(app, scope.goals)
                }
            }
            else -> scrollingSince = null
        }

        val due = pending.filterValues { p ->
            !now.isBefore(p.drift.reblockAt) && p.heldUntil?.let { now.isBefore(it) } != true
        }
        due.forEach { (pkg, p) ->
            pending.remove(pkg)
            actions += MonitorAction.Reblock(p.drift)
        }
        return actions
    }

    private fun visionDue(app: MonitoredApp, now: Instant): Boolean {
        if (visionInFlight != null || app.packageName in pending || isExempt(app, DriftCause.OFF_GOAL)) return false
        val last = lastVisionAt[app.packageName] ?: return true
        return Duration.between(last, now) >= config.visionCadence
    }

    private fun flag(app: MonitoredApp, cause: DriftCause, now: Instant, activity: String?): MonitorAction? {
        if (app.packageName in pending || isExempt(app, cause)) return null
        scrollingSince = null
        val drift = Drift(app, cause, now, now.plus(config.nudgeGrace), activity)
        pending[app.packageName] = Pending(drift)
        return MonitorAction.Nudge(drift)
    }

    private fun isExempt(app: MonitoredApp, cause: DriftCause): Boolean =
        app.batchIds.any { exemptions[it]?.contains(cause) == true }
}
