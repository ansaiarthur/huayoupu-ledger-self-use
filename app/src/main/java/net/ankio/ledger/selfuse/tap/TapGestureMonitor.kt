package net.ankio.ledger.selfuse.tap

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.ledger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * Owns the back-tap accelerometer listener for the accessibility-service process.
 *
 * The listener is completely separate from the shake listener: it has its own
 * SensorEventListener, HandlerThread and TapGestureDetector, and it never reads the shake
 * channel's enabled flag or its runtime state. It is active only while
 * TapRecognitionSettings.enabled is true, the screen is interactive and the keyguard is not
 * locked. Screen on/off and preference changes wake it through receivers/listeners.
 *
 * ### 2026-12-20: gates added after the v4 "still too sensitive" feedback
 *
 * The detector itself now only reacts to sharp impulses (see [TapGestureDetector]), which
 * already removes walking, picking the phone up and putting it down. Three more gates sit
 * in front of the screenshot:
 *  1. **Arming delay** ([ARMING_MS]): the listener starts exactly when the user unlocks,
 *     i.e. while the phone is being lifted and turned. The first second only warms the
 *     detector's filters and can never trigger.
 *  2. **Selected packages**: the trigger is refused unless the focused application window
 *     belongs to one of the apps chosen on the「指定应用」page (WeChat and Alipay by default).
 *  3. Every trigger, accepted or refused, keeps the raw waveform around it in a
 *     [TapWaveformStore], so the next exported report shows what the hand actually did.
 */
object TapGestureMonitor : SensorEventListener {
    private const val SAMPLING_PERIOD_US = 5_000
    /** The phone is still moving towards the face right after an unlock; never judge this window. */
    private const val ARMING_MS = 1_000L
    /** Raw samples kept before / after a trigger for the exported waveform. */
    private const val PRE_TRIGGER_MS = 1_500L
    private const val POST_TRIGGER_MS = 200L
    /** Room for the post-trigger samples (200 ms at up to ~600 Hz). */
    private const val POST_CAPACITY = 128
    /** An accepted trigger is written out as soon as its task id is known; this is the fallback. */
    private const val FINALIZE_DEADLINE_MS = 4_000L
    /** 30 ms at ~78 % amplitude: long enough to be felt while tapping, still unobtrusive. */
    private const val TAP_HAPTIC_MS = 30L
    private const val TAP_HAPTIC_AMPLITUDE = 200
    private const val EVENT_LOG_CAPACITY = 96
    private const val WAVEFORM_DIRECTORY = "tap_waveforms"

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var service: ScreenCaptureService? = null
    @Volatile private var registered = false
    private val events = TapEventLog(EVENT_LOG_CAPACITY)
    @Volatile private var detector = newDetector(TapGestureDetector.DEFAULT_SENSITIVITY)
    @Volatile private var lastStrength = 0f
    @Volatile private var lastDetectedAt = 0L
    @Volatile private var peakEventCount = 0L
    @Volatile private var triggerEventCount = 0L
    @Volatile private var movingIgnoredCount = 0L
    /** Kept for report compatibility: the gyro gate was removed on 2026-12-20, so this stays 0. */
    @Volatile private var gyroResetCount = 0L
    private val dispatchGate = AtomicBoolean(false)
    @Volatile private var lastDispatchAtMs = 0L
    @Volatile private var lastPeakMarker = -1L
    private var sensorManager: SensorManager? = null
    private var sensorThread: HandlerThread? = null
    /** Elapsed-realtime of the last successful registration; negative while not registered. */
    @Volatile private var armedAtElapsedMs = -1L
    private var preferences: SharedPreferences? = null
    private var receiverRegistered = false
    /** Latest raw samples, sensor thread only. */
    private val ring = TapSampleRing()
    /** The trigger whose post-trigger window is still being recorded. */
    @Volatile private var pending: PendingCapture? = null
    private val captureLock = Any()
    @Volatile private var store: TapWaveformStore? = null

    private class PendingCapture(
        val snapshot: TapTriggerSnapshot,
        /** Last sensor time that still belongs to the post-trigger window. */
        val postUntilMs: Long,
        /** Write the capture out even if the task id never arrives. */
        val deadlineMs: Long,
        /** True for accepted triggers: wait (until the deadline) for the task id / inspect result. */
        val waitsForTask: Boolean,
    )

    /** A detector wired to the tap diagnostics ring (the callback must never affect control flow). */
    private fun newDetector(sensitivity: Int): TapGestureDetector = TapGestureDetector(sensitivity).also { created ->
        created.onEvent = { kind, sensorAtMs, strength, gapMs, count ->
            events.add(TapEvent(kind, System.currentTimeMillis(), strength, gapMs, count, "sensorAtMs=$sensorAtMs"))
            if (kind == TapGestureDetector.EVENT_MOVING) movingIgnoredCount++
        }
    }

    private fun record(kind: String, strength: Float = -1f, gapMs: Long = -1L, count: Int = 0, detail: String = "") {
        events.add(TapEvent(kind, System.currentTimeMillis(), strength, gapMs, count, detail))
    }

    /** Called by TapScreenshotSession after the pre-screenshot privacy/target inspection. */
    fun noteInspect(outcome: String, packageName: String = "") {
        record("inspect_$outcome", detail = packageName)
        val refused = synchronized(captureLock) {
            val capture = pending ?: return
            val snapshot = capture.snapshot
            snapshot.inspect = outcome
            if (packageName.isNotEmpty()) snapshot.packageName = packageName
            // A capture still marked "pending" never reached the gate's accept path.
            if (snapshot.outcome == "pending") snapshot.outcome = "inspect_$outcome"
            snapshot.outcome != "accepted"
        }
        // "none"/"blocked"/"aborted" mean no task will ever be created: write it out now.
        if (refused) finalizePending()
    }

    /**
     * Called by TapScreenshotSession on the main thread once the focused window is one of
     * the「指定应用」: from here on the trigger is real, so record it and buzz. The buzz must
     * not happen earlier: a knock in any other app is refused silently.
     */
    fun confirmAccepted(service: ScreenCaptureService, packageName: String) {
        record("trigger_accepted", detail = packageName)
        synchronized(captureLock) {
            pending?.snapshot?.let {
                if (it.outcome == "pending") it.outcome = "accepted"
                if (packageName.isNotEmpty()) it.packageName = packageName
            }
        }
        vibrate(service)
    }

    /** Called by TapScreenshotSession when the focused app is not on the「指定应用」list. */
    fun noteContextRejected(packageName: String) {
        record("trigger_rejected", detail = "context:$packageName")
        synchronized(captureLock) {
            pending?.snapshot?.let {
                if (it.outcome == "pending") it.outcome = "context_rejected"
                it.packageName = packageName
            }
        }
        // Refused: no screenshot and no task, so nothing else will be appended.
        finalizePending()
    }

    /** Called by TapScreenshotSession once the trigger's recognition task exists. */
    fun attachTask(taskId: Long) {
        var late: TapTriggerSnapshot? = null
        synchronized(captureLock) {
            val current = pending
            if (current != null && current.snapshot.taskId == 0L) current.snapshot.taskId = taskId
            else late = store?.newestUnlinked()?.also { it.taskId = taskId }
        }
        // The task was created after the capture had been written out (a very slow tree walk):
        // rewrite it so the cleanup can still find the link.
        late?.let { persistAsync(it) }
    }

    /** Test seam: the live store once the accessibility service has loaded it, else null. */
    internal fun loadedWaveformStore(): TapWaveformStore? = store

    /**
     * Drops captures whose task no longer exists. Called by the one-tap cleanup and the
     * single-delete paths, so a removed "invalid bill" never leaves its waveform behind.
     */
    fun sweepWaveforms(app: LedgerApp) {
        val target = store ?: TapWaveformStore(File(app.filesDir, WAVEFORM_DIRECTORY)).also { it.load() }
        target.removeWhere { it.taskId != 0L && runCatching { !app.tasks.exists(it.taskId) }.getOrDefault(false) }
    }

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == TapRecognitionSettings.KEY_ENABLED || key == TapRecognitionSettings.KEY_SENSITIVITY) refresh()
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
            // USER_PRESENT can arrive a moment before KeyguardManager reports the keyguard
            // as unlocked. Re-read state shortly after, otherwise the listener stays idle
            // until the next unrelated settings change.
            if (intent?.action == Intent.ACTION_USER_PRESENT || intent?.action == Intent.ACTION_SCREEN_ON) {
                mainHandler.postDelayed({ refreshLocked() }, 400)
            }
        }
    }
    // Belt and braces for missing/late screen-unlock broadcasts: while tap recognition is
    // enabled and the screen is interactive but the listener is not registered, re-check.
    private val watchdog = object : Runnable {
        override fun run() { refreshLocked() }
    }

    /** Called from ScreenCaptureService.onServiceConnected(). Main thread. */
    fun attach(service: ScreenCaptureService) {
        if (this.service === service) { refreshLocked(); return }
        detachLocked()
        this.service = service
        preferences = service.ledger.getSharedPreferences(TapRecognitionSettings.PREFERENCES, Context.MODE_PRIVATE)
        preferences?.registerOnSharedPreferenceChangeListener(preferenceListener)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        receiverRegistered = try {
            if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else service.registerReceiver(screenReceiver, filter)
            true
        } catch (_: Exception) { false }
        loadStore(service.ledger)
        refreshLocked()
    }

    /** Called from ScreenCaptureService.releaseConnection(). */
    fun detach(service: ScreenCaptureService) {
        if (this.service === service) detachLocked()
    }

    private fun detachLocked() {
        stopSensor()
        preferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        preferences = null
        if (receiverRegistered) runCatching { service?.unregisterReceiver(screenReceiver) }
        receiverRegistered = false
        service = null
        store = null
    }

    /** Re-reads the persisted captures off the main thread and drops those whose task is gone. */
    private fun loadStore(app: LedgerApp) {
        app.scope.launch(Dispatchers.IO) {
            runCatching { app.taskRecovery.await() }
            val loaded = TapWaveformStore(File(app.filesDir, WAVEFORM_DIRECTORY))
            loaded.load()
            loaded.removeWhere { it.taskId != 0L && runCatching { !app.tasks.exists(it.taskId) }.getOrDefault(false) }
            synchronized(captureLock) { store = loaded }
        }
    }

    private fun persistAsync(snapshot: TapTriggerSnapshot) {
        val target = store ?: return
        service?.ledger?.scope?.launch(Dispatchers.IO) { target.upsert(snapshot) }
    }

    /** Re-read settings and screen state; safe from any thread. */
    fun refresh() { mainHandler.post { refreshLocked() } }

    private fun refreshLocked() {
        mainHandler.removeCallbacks(watchdog)
        val current = service ?: return
        val app = current.ledger
        detector.sensitivity = app.tapRecognition.sensitivity
        // While attached, ScreenCaptureService.current exists, so the accessibility service is
        // bound; there is no dependency on the shake channel's enabled state here.
        val shouldListen = app.tapRecognition.enabled && isAwake(current)
        if (shouldListen) startSensor(current) else stopSensor()
        if (app.tapRecognition.enabled && !registered && current.getSystemService(PowerManager::class.java)?.isInteractive == true) {
            mainHandler.postDelayed(watchdog, 1_000L)
        }
    }

    private fun isAwake(service: ScreenCaptureService): Boolean {
        val power = service.getSystemService(PowerManager::class.java)
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked == false
    }

    private fun startSensor(service: ScreenCaptureService) {
        if (registered) return
        val manager = service.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val thread = HandlerThread("ledger-tap-sensor").also { it.start() }
        val handler = Handler(thread.looper)
        val ok = try {
            manager.registerListener(this, sensor, SAMPLING_PERIOD_US, handler)
        } catch (_: Exception) { false }
        if (ok) {
            sensorManager = manager
            sensorThread = thread
            registered = true
            armedAtElapsedMs = SystemClock.elapsedRealtime()
            ring.clear()
            service.ledger.changed()
        } else {
            thread.quitSafely()
        }
    }

    private fun stopSensor() {
        val wasRegistered = registered
        if (wasRegistered) runCatching { sensorManager?.unregisterListener(this) }
        registered = false
        armedAtElapsedMs = -1L
        sensorThread?.quitSafely(); sensorThread = null
        sensorManager = null
        // The screen going off must not lose a capture that is still in its post-trigger window.
        synchronized(captureLock) {
            pending?.let { persistAsync(it.snapshot) }
            pending = null
        }
        ring.clear()
        detector = newDetector(detector.sensitivity)
        if (wasRegistered) service?.ledger?.changed()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!registered || event == null || event.values.size < 3) return
        if (event.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        val timeMs = event.timestamp / 1_000_000L
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        ring.add(timeMs, ax, ay, az)
        val armedAt = armedAtElapsedMs
        val armed = armedAt < 0 || SystemClock.elapsedRealtime() - armedAt >= ARMING_MS
        val stage = detector.sample(timeMs, ax, ay, az, armed)
        lastStrength = detector.lastPeakStrength
        if (detector.lastPeakAtMs != lastPeakMarker) {
            lastPeakMarker = detector.lastPeakAtMs
            if (detector.lastPeakAtMs >= 0) peakEventCount++
            service?.ledger?.changed()
        }
        if (stage) onTrigger(timeMs)
        trackPending(timeMs, ax, ay, az)
    }

    /** Decides what happens with a completed three-tap sequence and starts its waveform capture. */
    private fun onTrigger(timeMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDispatchAtMs < 1_500L || !dispatchGate.compareAndSet(false, true)) {
            record("trigger_suppressed", detail = if (now - lastDispatchAtMs < 1_500L) "gate_cooldown" else "gate_busy")
            beginCapture(timeMs, "suppressed:gate", "", waitsForTask = false)
            return
        }
        lastDispatchAtMs = now
        lastDetectedAt = System.currentTimeMillis()
        triggerEventCount++
        try {
            val current = service
            // Create the capture BEFORE dispatching: TapScreenshotSession runs on the main
            // thread and may call confirmAccepted()/noteContextRejected()/noteInspect() or
            // attachTask() before this (sensor) thread gets to run again. With the capture
            // already in place those callbacks land on it instead of being lost.
            beginCapture(timeMs, "pending", "", waitsForTask = true)
            val accepted = current?.let { TapScreenshotSession.trigger(it) } ?: false
            if (!accepted) {
                // Refused synchronously (disabled/cooldown/busy): no task will ever arrive.
                val reason = if (current == null) "disconnected" else TapScreenshotSession.lastRejectReason
                record("trigger_rejected", detail = reason)
                finishPending("rejected:$reason")
            }
        } finally { dispatchGate.set(false) }
    }

    private fun beginCapture(sensorTriggerMs: Long, outcome: String, packageName: String, waitsForTask: Boolean) {
        val waveform = ring.copySince(sensorTriggerMs - PRE_TRIGGER_MS, sensorTriggerMs, POST_CAPACITY) ?: return
        val armedAt = armedAtElapsedMs
        val armedAgo = if (armedAt < 0) -1 else (SystemClock.elapsedRealtime() - armedAt).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val snapshot = TapTriggerSnapshot(System.currentTimeMillis(), waveform, detector.threshold, detector.sensitivity,
            armedAgo, 0L, outcome, packageName, "")
        synchronized(captureLock) {
            // A new trigger always ends the previous capture (the 1.5 s cooldown makes this rare).
            pending?.let { persistAsync(it.snapshot) }
            pending = PendingCapture(snapshot, sensorTriggerMs + POST_TRIGGER_MS, sensorTriggerMs + FINALIZE_DEADLINE_MS, waitsForTask)
        }
    }

    /**
     * Ends the current capture immediately with [outcome] and writes it out. Used when the
     * trigger was refused synchronously, so no task or inspect result can follow.
     */
    private fun finishPending(outcome: String) {
        val snapshot = synchronized(captureLock) {
            val capture = pending ?: return
            pending = null
            if (capture.snapshot.outcome == "pending") capture.snapshot.outcome = outcome
            capture.snapshot
        }
        persistAsync(snapshot)
    }

    /**
     * Writes the pending capture out and stops recording. Used once the session has decided
     * that this trigger will not produce a task (refused by the「指定应用」gate, no target
     * window, privacy block, aborted).
     */
    private fun finalizePending() {
        val snapshot = synchronized(captureLock) {
            val capture = pending ?: return
            pending = null
            capture.snapshot
        }
        persistAsync(snapshot)
    }

    /** Appends post-trigger samples and writes the capture out once nothing more will be added. */
    private fun trackPending(timeMs: Long, ax: Float, ay: Float, az: Float) {
        val finished = synchronized(captureLock) {
            val capture = pending ?: return
            if (timeMs <= capture.postUntilMs) capture.snapshot.waveform.add(timeMs, ax, ay, az)
            val done = timeMs > capture.postUntilMs &&
                (!capture.waitsForTask || capture.snapshot.taskId != 0L || timeMs >= capture.deadlineMs)
            if (done) pending = null
            if (done) capture else null
        } ?: return
        persistAsync(finished.snapshot)
    }

    /**
     * Short confirmation buzz at the moment the third impulse is accepted.
     *
     * A plain one-shot is used instead of createWaveform or EFFECT_TICK: waveforms are
     * needlessly complex and some ROMs silently ignore EFFECT_TICK. vibrate() does require
     * android.permission.VIBRATE (a normal permission, declared in the manifest, never
     * requested at runtime), and hasVibrator()/runCatching cover devices where haptics are
     * disabled or the service is unavailable.
     */
    private fun vibrate(service: ScreenCaptureService) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= 31) {
                service.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                service.getSystemService(Vibrator::class.java)
            } ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createOneShot(TAP_HAPTIC_MS, TAP_HAPTIC_AMPLITUDE))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun packageLabels(app: LedgerApp): JSONObject = JSONObject().apply {
        app.tapRecognition.packages.forEach { put(it, TapApps.label(app.packageManager, it) ?: it) }
    }

    /** Snapshot for LedgerWebBridge.buildSnapshot(): tapRecognition:{enabled,permitted,status,...}. */
    fun snapshot(app: LedgerApp): JSONObject = JSONObject()
        .put("enabled", app.tapRecognition.enabled)
        .put("permitted", app.channels.permitted(ChannelSettings.Channel.OCR))
        .put("status", status(app))
        .put("sensitivity", app.tapRecognition.sensitivity)
        .put("threshold", TapGestureDetector.thresholdForSensitivity(app.tapRecognition.sensitivity).toDouble())
        .put("packages", JSONArray(app.tapRecognition.packages.toList()))
        .put("packageLabels", packageLabels(app))
        .put("stillMs", TapGestureDetector.STILL_MS)
        .put("armingMs", ARMING_MS)
        .put("lastStrength", lastStrength.toDouble())
        .put("lastDetectedAt", lastDetectedAt)
        .put("peakCount", peakEventCount)
        .put("triggerCount", triggerEventCount)
        .put("movingIgnoredCount", movingIgnoredCount)
        .put("gyroResetCount", gyroResetCount)
        .put("eventCount", events.size)
        .put("triggerSnapshots", store?.count() ?: 0)

    /**
     * Recent gesture-level events for the exported diagnostics report: accepted taps,
     * impulses refused by the stillness gate, sequence restarts/expiries, trigger
     * accept/reject reasons and what inspectTarget found. Bounded ring, oldest first.
     */
    fun diagnosticEvents(): JSONArray = JSONArray().apply {
        for (event in events.snapshot()) {
            val row = JSONObject().put("at", event.atMs).put("kind", event.kind)
            if (event.strength >= 0f) row.put("strength", event.strength.toDouble())
            if (event.gapMs >= 0L) row.put("gapMs", event.gapMs)
            if (event.count > 0) row.put("count", event.count)
            if (event.detail.isNotEmpty()) row.put("detail", event.detail)
            put(row)
        }
    }

    /**
     * Every stored trigger with its raw waveform (three axis columns; `t` holds sensor time
     * offsets in ms from `sinceMs`; values rounded to 0.01 m/s²). This is what makes a false
     * trigger visible after the fact: the event ring has usually rolled over by then.
     */
    fun diagnosticTriggers(): JSONArray = JSONArray().apply {
        store?.all()?.forEach { put(encodeSnapshot(it)) }
    }

    private fun encodeSnapshot(snapshot: TapTriggerSnapshot): JSONObject {
        val waveform = snapshot.waveform
        val t = JSONArray()
        val x = JSONArray()
        val y = JSONArray()
        val z = JSONArray()
        var index = 0
        while (index < waveform.size) {
            t.put(waveform.timeMs[index] - waveform.sinceMs)
            x.put(round2(waveform.x[index]))
            y.put(round2(waveform.y[index]))
            z.put(round2(waveform.z[index]))
            index++
        }
        val spanMs = if (waveform.size > 1) waveform.timeMs[waveform.size - 1] - waveform.sinceMs else 0L
        return JSONObject().put("triggerAt", snapshot.triggerWallMs)
            .put("sinceMs", waveform.sinceMs).put("triggerSensorAtMs", waveform.triggerAtMs)
            .put("preMs", waveform.triggerAtMs - waveform.sinceMs)
            .put("postMs", if (waveform.size > 0) waveform.timeMs[waveform.size - 1] - waveform.triggerAtMs else 0L)
            .put("sampleCount", waveform.size)
            .put("sampleHz", if (spanMs > 0) round2((waveform.size - 1) * 1000.0 / spanMs) else 0.0)
            .put("outcome", snapshot.outcome).put("package", snapshot.packageName).put("inspect", snapshot.inspect)
            .put("taskId", snapshot.taskId).put("threshold", snapshot.threshold.toDouble())
            .put("sensitivity", snapshot.sensitivity).put("armedAgoMs", snapshot.armedAgoMs)
            .put("t", t).put("x", x).put("y", y).put("z", z)
    }

    private fun round2(value: Float): Double = round2(value.toDouble())
    private fun round2(value: Double): Double = (value * 100).roundToLong() / 100.0

    fun status(app: LedgerApp): String {
        if (!app.tapRecognition.enabled) return "disabled"
        if (!app.channels.permitted(ChannelSettings.Channel.OCR)) return "waiting_permission"
        val current = ScreenCaptureService.current ?: return "disconnected"
        val power = current.getSystemService(PowerManager::class.java)
        if (power?.isInteractive != true) return "screen_off"
        val keyguard = current.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) return "locked"
        return if (registered) "running" else "starting"
    }
}
