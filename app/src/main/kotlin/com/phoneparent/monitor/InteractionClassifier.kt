package com.phoneparent.monitor

import java.time.Duration
import java.time.Instant

/** The accessibility event types the monitor listens to, reduced to what classification needs. */
enum class InteractionKind {
    /** TYPE_VIEW_SCROLLED. */
    SCROLL,

    /** TYPE_VIEW_TEXT_CHANGED. Only the fact that text changed is used, never the text. */
    TEXT_CHANGE,

    /** TYPE_VIEW_CLICKED. */
    TAP,

    /** TYPE_WINDOW_STATE_CHANGED: an activity, dialog, or panel came up. */
    WINDOW_CHANGE
}

/** One interaction signal from the foreground app. No content, only which app and what kind. */
data class InteractionEvent(val at: Instant, val packageName: String, val kind: InteractionKind)

/** What the user is doing in the foreground app right now. */
enum class InteractionState {
    /** A burst of scrolling: flicking through a feed or a list. */
    ACTIVE_SCROLLING,

    /** Typing: writing a message, a search, a note. */
    COMPOSING,

    /** Some light interaction (taps, a scroll or two) that is neither of the above. */
    INTERACTING,

    /** Nothing for a while: watching a video, reading one screen, or the phone left on. */
    PASSIVE_DWELL
}

/**
 * Classifies interaction in the one foreground app from its recent [InteractionEvent]s. Pure and
 * device-free: the accessibility service only feeds it events and asks for the state.
 *
 * Counts events of each kind within [MonitorConfig.classifierWindow]: enough text changes is
 * [InteractionState.COMPOSING] (checked first, since typing produces stray scrolls), else enough
 * scrolls is [InteractionState.ACTIVE_SCROLLING], else no activity at all for
 * [MonitorConfig.passiveDwellAfter] is [InteractionState.PASSIVE_DWELL]. Switching to another
 * app starts over. Not thread-safe; [DriftMonitor] owns it.
 */
class InteractionClassifier(private val config: MonitorConfig = MonitorConfig.DEFAULT) {

    var packageName: String? = null
        private set

    private val recent = ArrayDeque<InteractionEvent>()
    private var lastActivityAt: Instant? = null

    /** Records [event]; an event from a different app than the current one starts over for it. */
    fun record(event: InteractionEvent) {
        if (event.packageName != packageName) {
            packageName = event.packageName
            recent.clear()
        }
        recent.addLast(event)
        lastActivityAt = event.at
        prune(event.at)
    }

    /** Restarts the current app's dwell clock at [at] without recording an event for it. */
    fun touch(at: Instant) {
        if (packageName != null) lastActivityAt = at
    }

    /** Forgets the current app, e.g. when the screen goes off. */
    fun reset() {
        packageName = null
        recent.clear()
        lastActivityAt = null
    }

    /** The state of the current app at [now], or null before any event. */
    fun classify(now: Instant): InteractionState? {
        val since = lastActivityAt ?: return null
        prune(now)
        val texts = recent.count { it.kind == InteractionKind.TEXT_CHANGE }
        val scrolls = recent.count { it.kind == InteractionKind.SCROLL }
        return when {
            texts >= config.textEventsForComposing -> InteractionState.COMPOSING
            scrolls >= config.scrollEventsForScrolling -> InteractionState.ACTIVE_SCROLLING
            Duration.between(since, now) >= config.passiveDwellAfter -> InteractionState.PASSIVE_DWELL
            else -> InteractionState.INTERACTING
        }
    }

    private fun prune(now: Instant) {
        val cutoff = now.minus(config.classifierWindow)
        while (recent.isNotEmpty() && !recent.first().at.isAfter(cutoff)) recent.removeFirst()
    }
}
