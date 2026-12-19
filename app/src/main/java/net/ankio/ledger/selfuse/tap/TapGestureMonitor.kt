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
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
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
    private const val GYRO_MOVE_THRESHOLD = 3.0f   // rad/s; only a genuine large rotation rejects
    private const val GYRO_QUIET_MS = 300L
    /** 20 ms is enough to be felt and short enough to stay unnoticeable in daily use. */
    private const val TAP_HAPTIC_MS = 20L

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var service: ScreenCaptureService? = null
    @Volatile private var registered = false
    @Volatile private var detector = TapGestureDetector()
    @Volatile private var lastStrength = 0f
    @Volatile private var lastDetectedAt = 0L
    @Volatile private var peakEventCount = 0L
    @Volatile private var triggerEventCount = 0L
    private val dispatchGate = AtomicBoolean(false)
    @Volatile private var lastDispatchAtMs = 0L
    private var sensorManager: SensorManager? = null
    private var sensorThread: HandlerThread? = null
    @Volatile private var gyroRegistered = false
    @Volatile private var lastGyroMoveAtMs = -1L
    @Volatile private var lastPeakMarker = -1L
    private var preferences: SharedPreferences? = null
    private var receiverRegistered = false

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
        detector = TapGestureDetector(detector.sensitivity)
        if (wasRegistered) service?.ledger?.changed()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!registered || event == null || event.values.size < 3) return
        val timeMs = event.timestamp / 1_000_000L
        if (event.sensor?.type == Sensor.TYPE_GYROSCOPE) {
            if (gyroRegistered && sqrt(event.values[0] * event.values[0] + event.values[1] * event.values[1] + event.values[2] * event.values[2]) > GYRO_MOVE_THRESHOLD) {
                lastGyroMoveAtMs = timeMs
                detector.reset()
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
            if (now - lastDispatchAtMs < 1_500L || !dispatchGate.compareAndSet(false, true)) return
            lastDispatchAtMs = now
            lastDetectedAt = System.currentTimeMillis()
            triggerEventCount++
            try {
                // Confirm the trigger before any UI exists: the progress notification only
                // appears after the tree walk, and the result takes about a second.
                service?.let { vibrate(it) }
                service?.let { TapScreenshotSession.trigger(it) }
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
            vibrator.vibrate(VibrationEffect.createOneShot(TAP_HAPTIC_MS, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Snapshot for LedgerWebBridge.buildSnapshot(): tapRecognition:{enabled,permitted,status,...}. */
    fun snapshot(app: LedgerApp): JSONObject = JSONObject()
        .put("enabled", app.tapRecognition.enabled)
        .put("permitted", app.channels.permitted(ChannelSettings.Channel.OCR))
        .put("status", status(app))
        .put("sensitivity", app.tapRecognition.sensitivity)
        .put("lastStrength", lastStrength.toDouble())
        .put("lastDetectedAt", lastDetectedAt)
        .put("peakCount", peakEventCount)
        .put("triggerCount", triggerEventCount)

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
