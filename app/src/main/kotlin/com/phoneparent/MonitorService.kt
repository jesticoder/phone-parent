package com.phoneparent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.R as AppCompatR
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.phoneparent.monitor.Drift
import com.phoneparent.monitor.DriftMonitor
import com.phoneparent.monitor.InteractionEvent
import com.phoneparent.monitor.InteractionKind
import com.phoneparent.monitor.MonitorAction
import com.phoneparent.monitor.MonitorConfig
import com.phoneparent.monitor.MonitorScope
import com.phoneparent.monitor.MonitoringStatus
import com.phoneparent.monitor.ScreenshotSizing
import com.phoneparent.monitor.VisionRequest
import com.phoneparent.monitor.VisionResult
import com.phoneparent.monitor.VisionVerdict
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Flexible mode's behavioural monitor (the hybrid approach chosen 2026-09-21): an
 * [AccessibilityService] that turns scroll / text-change / tap / window events into
 * [InteractionEvent]s for the device-free [DriftMonitor], and carries out the [MonitorAction]s it
 * returns — the nudge overlay, the re-block (through [com.phoneparent.monitor.MonitorPolicy], i.e.
 * `PolicyEngine.revoke`), and, for sustained passive dwell only, a silent screenshot for the
 * [com.phoneparent.monitor.VisionJudge]. All decisions live in [DriftMonitor]; nothing here decides.
 *
 * What it reads: only each event's type and package. It is configured without window-content
 * access (`canRetrieveWindowContent="false"`), and though text-change events carry text, it is
 * never read. A screenshot is downscaled in memory, sent in that one vision request, and dropped;
 * it is never written to storage.
 *
 * Watches nothing unless setup is done in flexible mode and an app is under a live grant (see
 * [com.phoneparent.monitor.MonitorScope]); while nothing is monitored it narrows its own event
 * subscription to window changes only, to cost next to nothing. Device Owner can't switch it on:
 * the user enables it once in Settings (see [MonitoringOnboardingActivity]); until then the system
 * never binds it and flexible mode works as before.
 */
class MonitorService : AccessibilityService() {

    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }
    private val monitor: DriftMonitor get() = app.driftMonitor
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Serialises every [DriftMonitor] call and every effect, in event order. */
    private lateinit var worker: ScheduledExecutorService

    /** The vision network call, so a slow request never holds up event handling. */
    private lateinit var visionExecutor: ExecutorService

    private var tickFuture: ScheduledFuture<*>? = null
    private var lastScopeRead: Instant? = null
    private var subscribedToAll: Boolean? = null
    private lateinit var overlay: NudgeOverlay

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            runCatching { worker.execute { monitor.leaveForeground() } }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        worker = Executors.newSingleThreadScheduledExecutor()
        visionExecutor = Executors.newSingleThreadExecutor()
        overlay = NudgeOverlay(this)
        monitor.setTransientPackages(keyboardPackages(), overlays = setOf(SYSTEM_UI))
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        worker.execute { refreshScope() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val kind = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> InteractionKind.SCROLL
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> InteractionKind.TEXT_CHANGE
            AccessibilityEvent.TYPE_VIEW_CLICKED -> InteractionKind.TAP
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> InteractionKind.WINDOW_CHANGE
            else -> return
        }
        val packageName = event.packageName?.toString() ?: return
        val interaction = InteractionEvent(app.clock(), packageName, kind)
        runCatching { worker.execute { handle(interaction) } }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        // Switching the service off during a grace window must not dodge the pending re-block:
        // carry it out now instead of at the end of the window.
        val drifts = monitor.drainPending()
        if (drifts.isNotEmpty()) app.agentExecutor.execute { drifts.forEach { reblockQuietly(it) } }
        monitor.updateScope(MonitorScope.EMPTY)
        monitor.leaveForeground()
        if (::worker.isInitialized) {
            unregisterReceiver(screenOffReceiver)
            worker.shutdownNow()
            visionExecutor.shutdownNow()
            overlay.dismissAll()
        }
        super.onDestroy()
    }

    /** An app switch re-reads the monitored set first, so a grant made a moment ago is watched at once. */
    private fun handle(event: InteractionEvent) {
        if (event.packageName != monitor.foregroundPackage()) refreshScope()
        perform(monitor.onEvent(event))
    }

    private fun tick() {
        val now = app.clock()
        val last = lastScopeRead
        if (last == null || Duration.between(last, now) >= MonitorConfig.SCOPE_REFRESH_INTERVAL) refreshScope()
        perform(monitor.tick(now))
        if (!monitor.needsTicking()) stopTicking()
    }

    private fun refreshScope() {
        lastScopeRead = app.clock()
        perform(monitor.updateScope(app.monitorPolicy.readScope()))
        subscribe(all = !monitor.currentScope().isEmpty)
        if (monitor.needsTicking()) startTicking()
    }

    /** Narrows the event stream to window changes while nothing is monitored; widens it when something is. */
    private fun subscribe(all: Boolean) {
        if (subscribedToAll == all) return
        val info = serviceInfo ?: return
        info.eventTypes = if (all) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        } else {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        }
        serviceInfo = info
        subscribedToAll = all
    }

    private fun startTicking() {
        if (tickFuture != null) return
        val period = MonitorConfig.TICK_INTERVAL.toMillis()
        tickFuture = worker.scheduleWithFixedDelay(
            { runCatching { tick() }.onFailure { logError("tick failed", it) } },
            period, period, TimeUnit.MILLISECONDS
        )
    }

    private fun stopTicking() {
        tickFuture?.cancel(false)
        tickFuture = null
    }

    private fun perform(actions: List<MonitorAction>) {
        actions.forEach { action ->
            try {
                when (action) {
                    is MonitorAction.Nudge -> {
                        Log.i(TAG, "Drift (${action.drift.cause}) in ${action.drift.app.packageName}; nudged")
                        app.monitorPolicy.recordNudge(action.drift)
                        val text = app.monitorPolicy.nudgeText(action.drift)
                        val prompt = app.monitorPolicy.appealPrompt(action.drift)
                        val packageName = action.drift.app.packageName
                        mainHandler.post { overlay.showNudge(packageName, text) { appeal(packageName, text, prompt) } }
                        startTicking()
                    }
                    is MonitorAction.Reblock -> {
                        val packageName = action.drift.app.packageName
                        val reblocked = app.monitorPolicy.reblock(action.drift)
                        Log.i(TAG, "Drift in $packageName: grace over, re-blocked=$reblocked")
                        val label = app.monitorPolicy.label(packageName)
                        mainHandler.post {
                            overlay.dismiss(packageName)
                            if (reblocked) overlay.showNotice(getString(R.string.monitor_reblocked, label))
                        }
                        refreshScope()
                    }
                    is MonitorAction.Dismiss -> mainHandler.post { overlay.dismiss(action.packageName) }
                    is MonitorAction.CheckVision -> checkVision(action)
                }
            } catch (e: Exception) {
                logError("Carrying out $action failed", e)
            }
        }
    }

    /** Appeal tapped on the nudge: hold the re-block and open the agent chat for the user's side of it. */
    private fun appeal(packageName: String, context: String, prompt: String) {
        worker.execute {
            if (monitor.holdForAppeal(packageName, app.clock()) == null) return@execute
            mainHandler.post { startActivity(LauncherActivity.appealIntent(this, packageName, context, prompt)) }
        }
    }

    private fun checkVision(action: MonitorAction.CheckVision) {
        val packageName = action.app.packageName
        if (!screenIsOnAndUnlocked()) {
            monitor.onVisionFailed(packageName)
            return
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, worker, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        judge(action, result)
                    } catch (e: Exception) {
                        logError("Vision check failed", e)
                        monitor.onVisionFailed(packageName)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "takeScreenshot failed: $errorCode")
                    monitor.onVisionFailed(packageName)
                }
            })
        } catch (e: Exception) {
            monitor.onVisionFailed(packageName)
            throw e
        }
    }

    private fun judge(action: MonitorAction.CheckVision, result: ScreenshotResult) {
        val packageName = action.app.packageName
        val jpeg = try {
            encode(result)
        } finally {
            result.hardwareBuffer.close()
        }
        // Only judge a frame of the app it was taken for, still undisturbed.
        if (jpeg == null || !monitor.isDwellingIn(packageName, app.clock())) {
            monitor.onVisionFailed(packageName)
            return
        }
        val request = VisionRequest(jpeg, app.monitorPolicy.label(packageName), action.app.reason, action.goals)
        visionExecutor.execute {
            val verdict = try {
                app.visionJudge.judge(request)
            } catch (e: Exception) {
                logError("Vision check failed", e)
                VisionResult(VisionVerdict.UNSURE)
            }
            runCatching { worker.execute { perform(monitor.onVisionResult(packageName, verdict, app.clock())) } }
        }
    }

    /** Hardware frame -> downscaled JPEG bytes, in memory only. */
    private fun encode(result: ScreenshotResult): ByteArray? {
        val hardware = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace) ?: return null
        val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
        hardware.recycle()
        software ?: return null
        val (width, height) = ScreenshotSizing.scaled(software.width, software.height)
        val scaled = Bitmap.createScaledBitmap(software, width, height, true)
        if (scaled !== software) software.recycle()
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, MonitorConfig.SCREENSHOT_JPEG_QUALITY, out)
            scaled.recycle()
            out.toByteArray()
        }
    }

    private fun screenIsOnAndUnlocked(): Boolean {
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        return interactive && !locked
    }

    /** Keyboards' events say nothing about which app the user is in. */
    private fun keyboardPackages(): Set<String> = try {
        getSystemService(InputMethodManager::class.java)?.enabledInputMethodList?.mapTo(mutableSetOf()) { it.packageName }.orEmpty()
    } catch (e: Exception) {
        emptySet()
    }

    private fun reblockQuietly(drift: Drift) {
        try {
            app.monitorPolicy.reblock(drift)
        } catch (e: Exception) {
            logError("Re-block on shutdown failed", e)
        }
    }

    private fun logError(message: String, throwable: Throwable) {
        Log.e(TAG, message, throwable)
    }

    companion object {
        private const val TAG = "MonitorService"
        private const val SYSTEM_UI = "com.android.systemui"
    }
}

/**
 * The soft nudge: a small card at the top of the screen, drawn as an accessibility overlay (so it
 * needs no overlay permission and isn't subject to notification settings or Do Not Disturb). Never
 * blocks touches outside itself. Main thread only.
 */
private class NudgeOverlay(private val service: AccessibilityService) {

    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val shown = mutableMapOf<String, View>()
    private val handler = Handler(Looper.getMainLooper())

    fun showNudge(packageName: String, text: String, onAppeal: () -> Unit) {
        dismiss(packageName)
        val card = card(text).apply {
            addView(buttonRow(
                service.getString(R.string.monitor_nudge_ok) to { dismiss(packageName) },
                service.getString(R.string.monitor_nudge_appeal) to {
                    dismiss(packageName)
                    onAppeal()
                }
            ))
        }
        add(packageName, card)
    }

    /** A short notice that takes itself down. */
    fun showNotice(text: String) {
        val key = "notice"
        dismiss(key)
        add(key, card(text))
        handler.postDelayed({ dismiss(key) }, NOTICE_MS)
    }

    fun dismiss(key: String) {
        shown.remove(key)?.let { runCatching { windowManager.removeView(it) } }
    }

    fun dismissAll() {
        shown.keys.toList().forEach(::dismiss)
    }

    private fun add(key: String, view: View) {
        val params = WindowManager.LayoutParams(
            service.resources.displayMetrics.widthPixels - 2 * dp(OVERLAY_MARGIN_DP),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(OVERLAY_TOP_DP)
        }
        try {
            windowManager.addView(view, params)
            shown[key] = view
        } catch (e: Exception) {
            Log.e("NudgeOverlay", "Showing the overlay failed", e)
        }
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).toInt()

    /** The app's theme, so the overlay's buttons get the same plain-text style as the app. */
    private val themed = ContextThemeWrapper(service, R.style.Theme_PhoneParent)

    private fun card(text: String) = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(service, R.drawable.bg_overlay)
        setPadding(dp(20), dp(16), dp(12), dp(8))
        addView(TextView(service).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(service, R.color.pp_overlay_text))
            textSize = 15f
            setLineSpacing(0f, 1.1f)
            setPadding(0, 0, dp(8), dp(4))
        })
    }

    private fun buttonRow(vararg buttons: Pair<String, () -> Unit>) = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        buttons.forEach { (label, onClick) ->
            addView(MaterialButton(themed, null, AppCompatR.attr.borderlessButtonStyle).apply {
                this.text = label
                setOnClickListener { onClick() }
            })
        }
    }

    private companion object {
        const val NOTICE_MS = 6_000L
        const val OVERLAY_MARGIN_DP = 12
        const val OVERLAY_TOP_DP = 40
    }
}

/**
 * Whether [MonitorService] is switched on in Settings > Accessibility. Fails closed (off) on error,
 * which only ever means "no monitoring", never a block.
 */
class AndroidMonitoringStatus(private val context: Context) : MonitoringStatus {
    override fun enabled(): Boolean = try {
        val component = ComponentName(context, MonitorService::class.java)
        context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { info ->
                val service = info.resolveInfo?.serviceInfo ?: return@any false
                ComponentName(service.packageName, service.name) == component
            } == true
    } catch (e: Exception) {
        false
    }
}
