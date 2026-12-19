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
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.ledger
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import kotlin.math.sqrt

/**
 * Owns the back-tap accelerometer listener for the accessibility-service process.
 *
 * The listener is completely separate from the shake listener: it has its own
 * SensorEventListener, HandlerThread and TapGestureDetector, and it never reads the shake
 * channel's enabled flag or its runtime state. It is active only while
 * TapRecognitionSettings.enabled is true, the screen is interactive and the keyguard is not
 * locked. Screen on/off and preference changes wake it through receivers/listeners.
 */
object TapGestureMonitor : SensorEventListener {
    private const val SAMPLING_PERIOD_US = 5_000
    /**
     * Gyro gate. 3.0 rad/s with a 300 ms blackout was too eager: a hard back-tap rotates the
     * phone in the hand and could wipe the candidate sequence mid-way. 6.0 rad/s only reacts
     * to a genuinely fast turn, and the quiet window is shortened to 150 ms.
     */
    private const val GYRO_MOVE_THRESHOLD = 6.0f
    private const val GYRO_QUIET_MS = 150L
    /** 30 ms at ~78 % amplitude: long enough to be felt while tapping, still unobtrusive. */
    private const val TAP_HAPTIC_MS = 30L
    private const val TAP_HAPTIC_AMPLITUDE = 200
    private const val EVENT_LOG_CAPACITY = 48

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var service: ScreenCaptureService? = null
    @Volatile private var registered = false
    private val events = TapEventLog(EVENT_LOG_CAPACITY)
    @Volatile private var detector = newDetector(TapGestureDetector.DEFAULT_SENSITIVITY)
    @Volatile private var lastStrength = 0f
    @Volatile private var lastDetectedAt = 0L
    @Volatile private var peakEventCount = 0L
    @Volatile private var triggerEventCount = 0L
    @Volatile private var gyroResetCount = 0L
    private val dispatchGate = AtomicBoolean(false)
    @Volatile private var lastDispatchAtMs = 0L
    private var sensorManager: SensorManager? = null
    private var sensorThread: HandlerThread? = null
    @Volatile private var gyroRegistered = false
    @Volatile private var lastGyroMoveAtMs = -1L
    @Volatile private var lastPeakMarker = -1L
    private var preferences: SharedPreferences? = null
    private var receiverRegistered = false

    /** A detector wired to the tap diagnostics ring (the callback must never affect control flow). */
    private fun newDetector(sensitivity: Int): TapGestureDetector = TapGestureDetector(sensitivity).also { detector ->
        detector.onEvent = { kind, sensorAtMs, strength, gapMs, count ->
            events.add(TapEvent(kind, System.currentTimeMillis(), strength, gapMs, count, "sensorAtMs=$sensorAtMs"))
        }
    }

    private fun record(kind: String, strength: Float = -1f, gapMs: Long = -1L, count: Int = 0, detail: String = "") {
        events.add(TapEvent(kind, System.currentTimeMillis(), strength, gapMs, count, detail))
    }

    /** Called by TapScreenshotSession after the pre-screenshot privacy/target inspection. */
    fun noteInspect(outcome: String, packageName: String = "") {
        record("inspect_$outcome", detail = packageName)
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
            val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro != null) gyroRegistered = runCatching { manager.registerListener(this, gyro, SAMPLING_PERIOD_US, handler) }.getOrDefault(false)
            service.ledger.changed()
        } else {
            thread.quitSafely()
        }
    }

    private fun stopSensor() {
        val wasRegistered = registered
        if (wasRegistered) runCatching { sensorManager?.unregisterListener(this) }
        registered = false
        sensorThread?.quitSafely(); sensorThread = null
        sensorManager = null
        gyroRegistered = false
        lastGyroMoveAtMs = -1L
        detector = newDetector(detector.sensitivity)
        if (wasRegistered) service?.ledger?.changed()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!registered || event == null || event.values.size < 3) return
        val timeMs = event.timestamp / 1_000_000L
        if (event.sensor?.type == Sensor.TYPE_GYROSCOPE) {
            if (gyroRegistered) {
                val wx = event.values[0]
                val wy = event.values[1]
                val wz = event.values[2]
                val rate = sqrt(wx * wx + wy * wy + wz * wz)
                if (rate > GYRO_MOVE_THRESHOLD) {
                    lastGyroMoveAtMs = timeMs
                    gyroResetCount++
                    record("gyro_reset", detail = String.format(Locale.US, "rate=%.2f", rate))
                    detector.reset()
                }
            }
            return
        }
        if (event.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        if (lastGyroMoveAtMs >= 0 && timeMs - lastGyroMoveAtMs in 0..GYRO_QUIET_MS) {
            detector.reset()
            return
        }
        val stage = detector.sample(timeMs, event.values[0], event.values[1], event.values[2])
        lastStrength = detector.lastPeakStrength
        if (detector.lastPeakAtMs != lastPeakMarker) {
            lastPeakMarker = detector.lastPeakAtMs
            peakEventCount++
            service?.ledger?.changed()
        }
        if (stage) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastDispatchAtMs < 1_500L || !dispatchGate.compareAndSet(false, true)) {
                record("trigger_suppressed", detail = if (now - lastDispatchAtMs < 1_500L) "gate_cooldown" else "gate_busy")
                return
            }
            lastDispatchAtMs = now
            lastDetectedAt = System.currentTimeMillis()
            triggerEventCount++
            try {
                // Only buzz when the trigger is actually accepted. The old order (vibrate,
                // then let trigger reject on cooldown/busy) produced "it vibrated but nothing
                // happened" — and the confirmation should mean "recognition started".
                val accepted = service?.let { TapScreenshotSession.trigger(it) } ?: false
                if (accepted) {
                    record("trigger_accepted")
                    service?.let { vibrate(it) }
                } else {
                    record("trigger_rejected", detail = TapScreenshotSession.lastRejectReason)
                }
            } finally { dispatchGate.set(false) }
        }
    }

    /**
     * Short confirmation buzz at the moment the third peak is accepted.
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

    /** Snapshot for LedgerWebBridge.buildSnapshot(): tapRecognition:{enabled,permitted,status,...}. */
    fun snapshot(app: LedgerApp): JSONObject = JSONObject()
        .put("enabled", app.tapRecognition.enabled)
        .put("permitted", app.channels.permitted(ChannelSettings.Channel.OCR))
        .put("status", status(app))
        .put("sensitivity", app.tapRecognition.sensitivity)
        .put("threshold", TapGestureDetector.thresholdForSensitivity(app.tapRecognition.sensitivity).toDouble())
        .put("lastStrength", lastStrength.toDouble())
        .put("lastDetectedAt", lastDetectedAt)
        .put("peakCount", peakEventCount)
        .put("triggerCount", triggerEventCount)
        .put("gyroResetCount", gyroResetCount)
        .put("eventCount", events.size)

    /**
     * Recent gesture-level events for the exported diagnostics report: accepted peaks,
     * ignored ringing excursions, sequence restarts/expiries, gyro resets, trigger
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
