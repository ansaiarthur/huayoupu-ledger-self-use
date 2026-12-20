package net.ankio.ledger.selfuse.tap

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.RecognitionDiagnostics
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device checks for the v5 back-tap additions that cannot be covered on the JVM:
 *  - the launchable-app list and selected-app round trip used by the「指定应用」page;
 *  - per-trigger waveform files on real app storage, and their removal together with a
 *    cleaned-up recognition task;
 *  - the exported report carrying the waveform array.
 */
@RunWith(AndroidJUnit4::class)
class TapWaveformDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()
    private val directory get() = File(app.filesDir, "tap_waveforms")

    @Test fun launchableAppsIncludeWechatAndAlipay() {
        val apps = TapApps.launchable(app.packageManager, app.packageName)
        assertTrue("expected a realistic list, got ${apps.size}", apps.size > 10)
        assertTrue(apps.none { it.packageName == app.packageName })
        assertEquals("no duplicates", apps.size, apps.map { it.packageName }.toSet().size)
        val firstSystem = apps.indexOfFirst { it.system }
        if (firstSystem >= 0) assertTrue("user apps come first", apps.drop(firstSystem).all { it.system })
        val labels = apps.associate { it.packageName to it.label }
        assertEquals("微信", labels["com.tencent.mm"])
        assertEquals("支付宝", labels["com.eg.android.AlipayGphone"])
    }

    @Test fun selectedAppsDefaultToWechatAndAlipayAndRoundTrip() {
        val original = app.tapRecognition.packages
        val snapshot = JSONObject().put("packages", org.json.JSONArray(original.toList()))
        assertTrue(snapshot.has("packages"))
        try {
            // Defaults before any save (the fresh install state is what the page shows first).
            if (!app.getSharedPreferences(TapRecognitionSettings.PREFERENCES, 0).contains(TapRecognitionSettings.KEY_PACKAGES)) {
                assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), original)
            }
            val extra = TapApps.launchable(app.packageManager, app.packageName)
                .first { it.packageName !in original }.packageName
            app.tapRecognition.packages = original + extra
            assertEquals(original + extra, app.tapRecognition.packages)
            app.tapRecognition.packages = emptySet()
            assertEquals("an empty selection is kept, not replaced by defaults", emptySet<String>(), app.tapRecognition.packages)
        } finally {
            app.tapRecognition.packages = original
        }
        assertEquals(original, app.tapRecognition.packages)
    }

    @Test fun waveformFilesAreRemovedTogetherWithTheirCleanedTask() {
        val disk = TapWaveformStore(directory)
        disk.load()
        // When the accessibility service is bound in this process the monitor owns the live
        // store; write through it so the sweep sees the capture (production does the same).
        val live = TapGestureMonitor.loadedWaveformStore()
        val writer = live ?: disk
        val before = writer.all().map { it.triggerWallMs }.toSet()
        val taskId = app.tasks.create(Source.IMAGE, "tap:com.example.demo")
        try {
            val waveform = TapWaveform(1_000L, 2_500L, 12)
            repeat(12) { waveform.add(1_000L + it * 2L, 0.1f * it, -0.1f * it, 9.8f) }
            val capture = TapTriggerSnapshot(System.currentTimeMillis(), waveform, 5f, 50, 1_200, taskId, "accepted", "com.example.demo", "target")
            assertTrue(writer.upsert(capture))
            assertTrue("the capture must exist on disk", File(directory, "${capture.triggerWallMs}.tapw").exists())

            // While the task exists the capture stays (also after a fresh read from disk).
            val stillThere = TapWaveformStore(directory).also { it.load() }
            assertTrue(stillThere.all().any { it.triggerWallMs == capture.triggerWallMs && it.taskId == taskId })

            // Deleting the task (what「清理」/ delete does) and sweeping removes its waveform.
            app.tasks.delete(taskId)
            TapGestureMonitor.sweepWaveforms(app)
            assertFalse("the waveform must be gone after cleanup", File(directory, "${capture.triggerWallMs}.tapw").exists())
            if (live != null) assertTrue("it is gone from the live store too", live.all().none { it.triggerWallMs == capture.triggerWallMs })
            val after = TapWaveformStore(directory).also { it.load() }
            assertTrue(after.all().none { it.triggerWallMs == capture.triggerWallMs })
            assertTrue("older captures are untouched", after.all().map { it.triggerWallMs }.containsAll(before))
        } finally {
            if (app.tasks.exists(taskId)) app.tasks.delete(taskId)
        }
    }

    @Test fun exportedReportCarriesTheTriggerWaveformArray() {
        val report = JSONObject(RecognitionDiagnostics.encode(app))
        assertTrue(report.has("tapTriggers"))
        assertTrue(report.getJSONArray("tapTriggers").length() >= 0)
        val tap = report.getJSONObject("tapRecognition")
        assertTrue(tap.has("movingIgnoredCount"))
        assertTrue(tap.has("triggerSnapshots"))
    }

    /**
     * The「指定应用」gate: with no app selected the session must refuse the trigger before the
     * screenshot — no recognition task, no feedback, and a `context:` rejection in the event
     * ring. (The waveform for such a trigger is created by the sensor path in
     * TapGestureMonitor, which a test cannot inject into; the store side is covered above.)
     */
    @Test fun triggerWithNoSelectedAppCreatesNoTaskAndIsRecordedAsContextRejected() {
        val service = ScreenCaptureService.current ?: return
        val original = app.tapRecognition.packages
        val tasksBefore = app.tasks.snapshot(500, 0L, Long.MAX_VALUE).length()
        try {
            app.tapRecognition.packages = emptySet()
            assertTrue("the session must accept the trigger and refuse it inside", TapScreenshotSession.trigger(service))
            // The session runs on the main dispatcher; give it time to reach the gate.
            Thread.sleep(1_500)
            assertEquals("no recognition task may be created", tasksBefore, app.tasks.snapshot(500, 0L, Long.MAX_VALUE).length())
            val events = TapGestureMonitor.diagnosticEvents()
            val kinds = (0 until events.length()).map { events.getJSONObject(it) }
            assertTrue("expected a context rejection, got $kinds",
                kinds.any { it.optString("kind") == "trigger_rejected" && it.optString("detail").startsWith("context:") })
        } finally {
            app.tapRecognition.packages = original
        }
    }
}
