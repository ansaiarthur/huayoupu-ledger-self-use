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
import java.io.ByteArrayOutputStream

/**
 * Three-tier accuracy regression for the back-tap downscaling (1800 / 1440 / 1280).
 *
 * The back-tap path now prepares its screenshot at 1280 px instead of the 1800 px default.
 * This test proves that the change cannot silently alter what the bundled engine reads: for
 * every synthetic bill page, all three tiers must produce the same amount, merchant and
 * transaction id. Any difference means the tier must be rolled back to 1440 or 1800.
 *
 * It also pins the default-equivalence contract of OcrClient.prepareScreenshot: omitting the
 * new parameters must reproduce the historical 1800 px / JPEG 88 encoding exactly, because
 * shake, image import and automatic capture still call it without arguments.
 */
@RunWith(AndroidJUnit4::class)
class TapResolutionAccuracyTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private data class Expectation(val amountCents: Long, val merchant: String, val transactionId: String?)

    @Test fun everyTierReadsTheSameAmountMerchantAndOrderNumber() = runBlocking {
        for ((name, build) in pages()) {
            val bitmap = build()
            try {
                val results = TIERS.map { tier ->
                    val prepared = OcrClient(context).prepareScreenshot(bitmap, maxLongestSide = tier)
                    // A smaller limit must actually shrink the encoded image, otherwise the
                    // comparison below would be meaningless.
                    val decoded = android.graphics.BitmapFactory.decodeByteArray(prepared, 0, prepared.size)
                    val longest = try { maxOf(decoded.width, decoded.height) } finally { decoded.recycle() }
                    assertTrue("$name at $tier produced a ${longest}px image", longest <= tier)

                    val result = LocalRecognitionClient(context).recognizePrepared(
                        prepared,
                        origin = "tap:com.eg.android.AlipayGphone",
                    )
                    val bill = requireNotNull(result.bill) { "$name at $tier: ${result.rawText}" }
                    Triple(bill.amountCents, bill.merchant, bill.transactionId)
                }
                val baseline = results.first()
                assertTrue("$name baseline amount must be readable", baseline.first != null)
                for ((index, tier) in TIERS.withIndex()) {
                    assertEquals("$name amountCents at ${tier}px", baseline.first, results[index].first)
                    assertEquals("$name merchant at ${tier}px", baseline.second, results[index].second)
                    assertEquals("$name transactionId at ${tier}px", baseline.third, results[index].third)
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun defaultParametersReproduceTheHistoricalEncoding() {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(Color.WHITE)
            val client = OcrClient(context)
            val implicit = client.prepareScreenshot(bitmap)
            val explicit = client.prepareScreenshot(
                bitmap,
                maxLongestSide = OcrClient.DEFAULT_LONGEST_SIDE,
                quality = OcrClient.DEFAULT_JPEG_QUALITY,
            )
            // Same defaults must mean the same bytes: the three legacy call sites pass nothing.
            assertTrue("default encoding must be byte-identical", implicit.contentEquals(explicit))

            val decoded = android.graphics.BitmapFactory.decodeByteArray(implicit, 0, implicit.size)
            val longest = try { maxOf(decoded.width, decoded.height) } finally { decoded.recycle() }
            assertEquals("default longest side", 1800, longest)
        } finally {
            bitmap.recycle()
        }
    }

    /** Real-shaped bill pages; the tap path meets these in the payment applications. */
    private fun pages(): List<Pair<String, () -> Bitmap>> = listOf(
        "alipay-detail" to { alipayDetail() },
        "wechat-detail" to { wechatDetail() },
        "taobao-order" to { taobaoOrder() },
    )

    private fun alipayDetail(): Bitmap {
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

    private fun wechatDetail(): Bitmap {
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
        text("转账成功", 390f, 180f, 62f, true)
        text("知余咖啡店", 395f, 470f, 56f)
        text("- ¥ 128.00", 300f, 690f, 108f, true)
        text("转账时间", 85f, 1140f, 45f)
        text("2026-12-19 09:15:02", 420f, 1140f, 42f)
        text("转账单号", 85f, 1280f, 45f)
        text("1000050001202612190012345678", 340f, 1280f, 34f)
        return image
    }

    private fun taobaoOrder(): Bitmap {
        val image = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun text(value: String, x: Float, y: Float, size: Float) {
            paint.color = Color.rgb(25, 30, 35)
            paint.textSize = size
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            canvas.drawText(value, x, y, paint)
        }
        text("已发货", 440f, 200f, 56f)
        text("知余咖啡店", 180f, 620f, 58f)
        text("实付款 ¥26.90", 700f, 1120f, 42f)
        text("订单信息", 60f, 1300f, 38f)
        text("支付宝交易号", 60f, 1420f, 36f)
        text("202610171234567890123456", 450f, 1420f, 28f)
        text("付款时间", 60f, 1560f, 36f)
        text("2026-10-17 13:11:55", 550f, 1560f, 32f)
        return image
    }

    private fun encode(bitmap: Bitmap) = ByteArrayOutputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it))
        it.toByteArray()
    }

    private companion object {
        /** Ascending tiers compared by the regression: historical default, middle, new tap value. */
        val TIERS = listOf(1800, 1440, 1280)
    }
}
