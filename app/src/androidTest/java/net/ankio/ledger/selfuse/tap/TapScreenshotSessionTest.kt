package net.ankio.ledger.selfuse.tap

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.CaptureRuntime
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.SyntheticRecognitionBackend
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TapScreenshotSessionTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    private fun response(): JSONObject {
        val json = JSONObject().put("is_bill", true).put("amount", "28.50").put("direction", "expense")
            .put("merchant", "合成咖啡店").put("category", "餐饮").put("transaction_id", UUID.randomUUID().toString())
            .put("occurred_at", LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
            .put("raw_text", "支付成功 支付金额 28.50元 商户 合成咖啡店").put("reliable", true)
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", json.toString()))))
    }

    @Test fun screenshotPipelineUsesCaptureProcessorWithTapOriginWhileOcrChannelAndCaptureRuntimeAreOff() = runBlocking {
        val before = app.store.all().map { it.uid }.toSet()
        val wasEnabled = app.channels.enabled(ChannelSettings.Channel.OCR)
        app.channels.set(ChannelSettings.Channel.OCR, false)
        assertFalse(app.channels.enabled(ChannelSettings.Channel.OCR))
        assertFalse(CaptureRuntime.running)
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        var recordId = 0L
        var taskId = 0L
        try {
            val client = OcrClient(app, SyntheticRecognitionBackend { _, _, _, guard -> assertTrue(guard()); response() })
            val result = TapScreenshotSession.processImage(app, bitmap, "com.tencent.mm", client)
            assertTrue(result.toString(), result is IngestResult.Saved)
            val record = (result as IngestResult.Saved).record
            recordId = record.id
            val saved = app.store.get(record.id)!!
            assertEquals(2850L, saved.bill.amountCents)
            assertEquals("合成咖啡店", saved.bill.merchant)
            assertEquals("tap:com.tencent.mm", saved.capture.origin)
            assertEquals(Source.IMAGE, saved.capture.source)
            val tasks = app.tasks.snapshot(200)
            for (i in 0 until tasks.length()) {
                val task = tasks.getJSONObject(i)
                if (task.optLong("recordId", 0) == record.id) taskId = task.getLong("id")
            }
            assertTrue(taskId > 0)
            assertTrue(taskId.toString() + tasks.toString(), tasks.toString().contains("\"origin\":\"tap:com.tencent.mm\""))
        } finally {
            if (taskId > 0) app.tasks.delete(taskId)
            if (recordId > 0) app.store.delete(recordId)
            app.store.all().filter { it.uid !in before }.forEach { app.store.delete(it.id) }
            app.recognitionSession.invalidate()
            bitmap.recycle()
            app.channels.set(ChannelSettings.Channel.OCR, wasEnabled)
        }
    }
}
