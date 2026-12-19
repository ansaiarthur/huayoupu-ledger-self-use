package net.ankio.ledger.selfuse.tap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.ocr.LocalRecognitionClient
import net.ankio.ledger.ocr.OcrClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device recognition cost per input resolution, for the third-round performance record.
 *
 * It measures the full local pipeline (prepareScreenshot + LocalRecognitionClient.recognizePrepared)
 * on one realistic bill page at 1800, 1440 and 1280 px, takes the median of several runs, and
 * prints the numbers so they can be recorded in the development document. It also asserts the
 * three tiers agree, so a timing win can never be bought with a wrong amount.
 *
 * This is a measurement, not a gate: the timings depend on the device and are printed for the
 * record, while only the accuracy equality is asserted.
 */
@RunWith(AndroidJUnit4::class)
class TapResolutionBenchmarkTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun printRecognitionCostPerResolution() = runBlocking {
        val bitmap = billPage()
        try {
            val client = OcrClient(context)
            val rows = mutableListOf<String>()
            var baselineAmount: Long? = null
            for (tier in TIERS) {
                val prepared = client.prepareScreenshot(bitmap, maxLongestSide = tier)
                val samples = mutableListOf<Long>()
                var amount: Long? = null
                var merchant: String? = null
                // One warm-up call is discarded: the first recognition pays engine setup.
                repeat(RUNS + 1) { index ->
                    val started = System.nanoTime()
                    val result = LocalRecognitionClient(context).recognizePrepared(
                        prepared,
                        origin = "tap:com.eg.android.AlipayGphone",
                    )
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    if (index > 0) samples.add(elapsed)
                    amount = result.bill?.amountCents
                    merchant = result.bill?.merchant
                }
                val median = samples.sorted()[samples.size / 2]
                if (baselineAmount == null) baselineAmount = amount
                assertEquals("$tier amount", baselineAmount, amount)
                assertEquals("$tier merchant", "李国红蔬菜店", merchant)
                rows.add("$tier: median=${median}ms samples=${samples.sorted()} bytes=${prepared.size}")
            }
            // Printed to logcat for the record; the doc records the observed values.
            println("TAP_RESOLUTION_BENCH " + rows.joinToString(" | "))
            rows.forEach { println("TAP_RESOLUTION_BENCH $it") }
            assertTrue(rows.size == TIERS.size)
        } finally {
            bitmap.recycle()
        }
    }

    private fun billPage(): Bitmap {
        val image = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun text(value: String, x: Float, y: Float, size: Float, bold: Boolean = false) {
            paint.color = Color.rgb(25, 30, 35)
            paint.textSize = size
            paint.typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            canvas.drawText(value, x, y, paint)
        }
        text("支付成功", 390f, 180f, 64f, true)
        text("李国红蔬菜店", 395f, 480f, 58f)
        text("-10.70", 300f, 700f, 112f, true)
        text("支付时间", 85f, 1150f, 45f)
        text("2026-12-19 12:48:30", 420f, 1150f, 42f)
        text("支付方式", 85f, 1290f, 45f)
        text("余额宝", 420f, 1290f, 45f)
        text("订单号", 85f, 1430f, 45f)
        text("2026121922001122334455667788", 300f, 1430f, 36f)
        return image
    }

    private companion object {
        val TIERS = listOf(1800, 1440, 1280)
        const val RUNS = 3
    }
}
