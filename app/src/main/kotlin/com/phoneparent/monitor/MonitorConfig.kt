package com.phoneparent.monitor

import java.time.Duration

/**
 * Every threshold and knob of flexible mode's behavioural monitoring, in one place. The event
 * thresholds assume the service receives events unthrottled (`notificationTimeout="0"` in
 * res/xml/monitor_accessibility.xml): a non-zero timeout *debounces* each event type — every new
 * event re-arms the delay — so a continuous scroll would arrive as one event when it stops
 * (measured on the emulator: 1 scroll event in 25 s of scrolling at 250 ms, 34 in 3.5 s at 0).
 * Views themselves already rate-limit scroll events to one per 100 ms.
 */
data class MonitorConfig(
    /** How far back [InteractionClassifier] looks when classifying the foreground app. */
    val classifierWindow: Duration = Duration.ofSeconds(10),
    /** Scroll events within [classifierWindow] that count as active scrolling. The prototype saw
     *  25 in 5 s of Chrome scrolling and a single stray one while typing; this emulator gives
     *  roughly 10 per second of swiping, in native lists and Chrome alike. */
    val scrollEventsForScrolling: Int = 10,
    /** Text-change events within [classifierWindow] that count as composing. Composing wins over
     *  scrolling: typing produces the odd stray scroll, never the other way round. */
    val textEventsForComposing: Int = 3,
    /** No scroll, text, tap, or screen change for this long in the foreground app = passive dwell. */
    val passiveDwellAfter: Duration = Duration.ofSeconds(30),
    /** An unbroken run of active scrolling this long in a granted app is drift. Short enough to
     *  count as "caught instantly" next to the vision cadence. */
    val scrollingDriftAfter: Duration = Duration.ofSeconds(15),
    /**
     * THE cadence knob: the least time between two screenshots + vision checks of the same app
     * while it stays in passive dwell. Only passive dwell ever escalates to vision; scrolling is
     * caught on-device regardless. A shorter cadence means more calls: the 2026-09-21 decision
     * put 1 minute at roughly 4x the spend of the 2-minute default.
     */
    val visionCadence: Duration = Duration.ofMinutes(2),
    /** Time between the nudge and the re-block, to wrap up or appeal. */
    val nudgeGrace: Duration = Duration.ofSeconds(60),
    /** How long an appeal holds the re-block while the user writes to the agent. */
    val appealHold: Duration = Duration.ofMinutes(3)
) {
    companion object {
        val DEFAULT = MonitorConfig()

        /** How often the service re-evaluates time-based rules (dwell, grace) while it matters. */
        val TICK_INTERVAL: Duration = Duration.ofSeconds(5)

        /** How often the monitored set is re-read while it is non-empty (an app switch re-reads it too). */
        val SCOPE_REFRESH_INTERVAL: Duration = Duration.ofSeconds(30)

        /** Vision checks default to Claude Haiku 4.5: a cheap, fast yes/no on one frame. The owner can
         *  pick another model at runtime ([com.phoneparent.agent.AgentSettings]). */
        const val VISION_MODEL = "claude-haiku-4-5"
        const val VISION_MAX_TOKENS = 512L

        /** Longest edge of the downscaled screenshot sent to the vision check, in pixels. */
        const val SCREENSHOT_MAX_EDGE = 1024
        const val SCREENSHOT_JPEG_QUALITY = 70
    }
}
