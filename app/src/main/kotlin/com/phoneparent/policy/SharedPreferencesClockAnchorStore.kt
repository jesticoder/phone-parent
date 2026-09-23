package com.phoneparent.policy

import android.content.Context
import java.time.Instant

/** Plain [android.content.SharedPreferences]: a bare (timestamp, elapsed-realtime) pair, not
 *  policy state itself, the same rationale [com.phoneparent.LauncherPrefs] documents for using
 *  SharedPreferences over Room/DataStore. */
class SharedPreferencesClockAnchorStore(context: Context) : ClockAnchorStore {

    private val prefs = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun load(): ClockAnchor? {
        if (!prefs.contains(KEY_EFFECTIVE_NOW_MS)) return null
        val effectiveNowMs = prefs.getLong(KEY_EFFECTIVE_NOW_MS, 0L)
        val elapsedRealtimeMs = prefs.getLong(KEY_ELAPSED_REALTIME_MS, 0L)
        return ClockAnchor(Instant.ofEpochMilli(effectiveNowMs), elapsedRealtimeMs)
    }

    override fun save(anchor: ClockAnchor) {
        prefs.edit()
            .putLong(KEY_EFFECTIVE_NOW_MS, anchor.effectiveNow.toEpochMilli())
            .putLong(KEY_ELAPSED_REALTIME_MS, anchor.elapsedRealtimeMillis)
            .apply()
    }

    private companion object {
        const val FILE_NAME = "clock_anchor"
        const val KEY_EFFECTIVE_NOW_MS = "effective_now_ms"
        const val KEY_ELAPSED_REALTIME_MS = "elapsed_realtime_ms"
    }
}
