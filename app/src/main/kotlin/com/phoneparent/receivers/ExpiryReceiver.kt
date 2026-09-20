package com.phoneparent.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.phoneparent.PhoneParentApplication

/**
 * Fired by [com.phoneparent.policy.AlarmManagerExpiryScheduler] when a grant's window ends.
 * This is a best-effort nudge, not the sole source of truth: if the process is dead when this
 * should have fired, [PhoneParentApplication]'s startup reconciliation catches the same expired
 * grant by comparing expiresAt to now, so a missed alarm re-suspends late rather than extending.
 */
class ExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val batchId = intent.getStringExtra(EXTRA_BATCH_ID)
        if (batchId == null) {
            Log.w(TAG, "ExpiryReceiver fired with no batchId")
            return
        }
        val app = context.applicationContext as PhoneParentApplication
        val pendingResult = goAsync()
        app.policyExecutor.execute {
            try {
                app.policyEngine.onExpiry(batchId)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val EXTRA_BATCH_ID = "batchId"
        private const val TAG = "ExpiryReceiver"
    }
}
