package net.ankio.ledger.selfuse.tap

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.data.RecognitionDiagnostics
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 2026-12-19 evening: the exported diagnostics report must explain the tap-gesture layer.
 * Before this the report had no tapRecognition snapshot and no event ring at all, so
 * "tapped but nothing happened" could not be diagnosed from a user's export.
 */
@RunWith(AndroidJUnit4::class)
class TapDiagnosticsTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test fun exportedReportCarriesTapSnapshotAndRecentGestureEvents() {
        TapGestureMonitor.noteInspect("none")
        val report = JSONObject(RecognitionDiagnostics.encode(app))
        val tap = report.getJSONObject("tapRecognition")
        assertTrue(tap.has("sensitivity"))
        assertTrue(tap.has("threshold"))
        assertTrue(tap.has("peakCount"))
        assertTrue(tap.has("triggerCount"))
        assertTrue(tap.has("gyroResetCount"))
        // 2026-12-20: the selected-app gate and the per-trigger waveform list.
        assertTrue(tap.has("packages"))
        assertTrue(tap.getJSONArray("packages").length() >= 1)
        assertTrue(report.has("tapTriggers"))
        assertEquals("no trigger recorded yet in this test process", 0, report.getJSONArray("tapTriggers").length())
        val events = report.getJSONArray("tapEvents")
        assertTrue("expected at least the inspect event we just recorded", events.length() >= 1)
        val last = events.getJSONObject(events.length() - 1)
        assertEquals("inspect_none", last.getString("kind"))
        assertTrue(last.has("at"))
    }
}
