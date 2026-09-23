package com.phoneparent

import android.app.Notification
import android.app.Person
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.phoneparent.agent.GateOutcome
import com.phoneparent.agent.NotificationGate
import com.phoneparent.agent.NotificationGateStatus
import com.phoneparent.agent.PostedNotification
import com.phoneparent.data.PolicyDatabase
import com.phoneparent.data.RoomContactAllowanceStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The phase-5 ContactGate: a [NotificationListenerService] that, while the agent has a live contact
 * allowance in effect, holds back every notification except those from an allowed contact and
 * delivers the held ones in batches. It does the per-person filtering the platform's DND can't (see
 * [com.phoneparent.agent.PriorityDnd.letContactsThrough]); the decision itself is the device-free
 * [NotificationGate] / [com.phoneparent.agent.ContactGateDecider], so it is unit-tested off-device.
 *
 * Privacy (PLAN.md table): notification contents and contact names are read here and matched
 * locally; none of it leaves the phone. Only the gate's availability and the allowance summaries
 * already carried by [com.phoneparent.agent.ContextBuilder] ever reach the agent.
 *
 * Access is a one-time Settings grant (notification-listener access). When it is not granted the
 * system never binds this service, so it simply doesn't run — nothing crashes, and the agent is
 * told the gate is unavailable via [AndroidNotificationGateStatus], mirroring usage/DND access.
 */
class ContactGateService : NotificationListenerService() {

    private val gate: NotificationGate by lazy {
        NotificationGate(
            contacts = RoomContactAllowanceStore(PolicyDatabase.get(this).contactAllowanceDao()),
            selfPackage = packageName,
            onError = { message, throwable -> Log.e(TAG, message, throwable) }
        )
    }

    /**
     * The gate's read of the (Room) allowance store must run off the main thread — Room forbids
     * synchronous main-thread queries and would throw on every posted notification, making the gate
     * fail open and hold nothing. A single background thread also serialises the evaluate/snooze
     * work and every [NotificationGate.forget], keeping them ordered with the gate's held-set
     * bookkeeping.
     */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        val posted = summarise(sbn) ?: return
        worker.execute {
            when (val outcome = gate.evaluate(posted)) {
                GateOutcome.LetThrough -> Unit
                is GateOutcome.Hold -> try {
                    snoozeNotification(sbn.key, outcome.delayMs)
                } catch (e: Exception) {
                    // Couldn't hold it back; forget it so it isn't stuck as "held" and it stays visible.
                    gate.forget(sbn.key)
                    Log.e(TAG, "snoozeNotification failed", e)
                }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        // Our own snooze removes the notification too; ignore that, or its re-post looks fresh and
        // would be held forever. Any other removal (user dismissed, app cancelled) clears tracking.
        if (reason != REASON_SNOOZED) worker.execute { gate.forget(sbn.key) }
    }

    private fun summarise(sbn: StatusBarNotification): PostedNotification? = try {
        val notification = sbn.notification ?: return null
        PostedNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            isOngoing = sbn.isOngoing,
            category = notification.category,
            candidateNames = candidateNames(notification),
            isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        )
    } catch (e: Exception) {
        Log.e(TAG, "Reading a posted notification failed", e)
        null
    }

    /** Sender/handle hints pulled locally for on-device contact matching; never sent anywhere. */
    private fun candidateNames(notification: Notification): List<String> {
        val extras = notification.extras ?: return emptyList()
        val names = mutableListOf<String>()
        fun add(value: CharSequence?) {
            value?.toString()?.takeIf { it.isNotBlank() }?.let(names::add)
        }
        add(extras.getCharSequence(Notification.EXTRA_TITLE))
        add(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))
        val people = extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
        people?.forEach { add(it.name) }
        return names
    }

    companion object {
        private const val TAG = "ContactGateService"
    }
}

/**
 * Reads whether notification-listener access has been granted to Phone Parent. Used by
 * [com.phoneparent.agent.ContextBuilder] so the agent can tell the user when "block everything
 * else" isn't actually being enforced. Fails closed (unavailable) on any error.
 */
class AndroidNotificationGateStatus(private val context: Context) : NotificationGateStatus {
    override fun available(): Boolean = try {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    } catch (e: Exception) {
        false
    }
}
