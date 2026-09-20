package com.phoneparent.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phoneparent.PhoneParentApplication

/**
 * Fired by [com.phoneparent.policy.AlarmManagerExpiryScheduler] when a grant's window ends, or
 * when a reconcile pass that could not complete asks to be retried. Either way it just runs a
 * reconcile: which grants are over is derived from persisted expiresAt, never from the alarm
 * that happened to fire, so a missed alarm re-suspends late rather than extending, and an alarm
 * that fires early leaves the grant running with its alarm re-armed.
 */
class ExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as PhoneParentApplication
        val pendingResult = goAsync()
        app.policyExecutor.execute {
            try {
                app.policyEngine.reconcile()
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_RETRY = "com.phoneparent.action.RECONCILE_RETRY"
    }
}
