package net.ankio.ledger.ocr

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** One bundled recognizer for capture, import and automatic bookkeeping. */
class OcrClient(context: Context, private val backend: RecognitionBackend =
    RecognitionBackend { image, prepared, guard, liveAt, expenseOnly, origin ->
        LocalRecognitionClient(context).recognizePrepared(
            image,onPrepared=prepared,stillAllowed=guard,livePaymentAt=liveAt,expenseOnly=expenseOnly,origin=origin)
    }) {
    suspend fun recognize(bitmap: Bitmap,onPrepared:(ByteArray)->Unit={},stillAllowed:()->Boolean={true}):RecognitionResult =
        recognizePrepared(prepareScreenshot(bitmap),onPrepared,stillAllowed)
    suspend fun recognizePrepared(image:ByteArray,onPrepared:(ByteArray)->Unit={},stillAllowed:()->Boolean={true},
        livePaymentAt:Long?=null,expenseOnly:Boolean=false,origin:String=""):RecognitionResult =
        backend.recognize(image,onPrepared,stillAllowed,livePaymentAt,expenseOnly,origin)
    /**
     * Encode a screenshot for recognition.
     *
     * The optional limits exist so the back-tap path can submit a smaller image: PaddleOCR's
     * detection stage rescales the whole page and the recognition stage works per text line,
     * so fewer input pixels shorten the run. Their defaults reproduce the previous behaviour
     * exactly, so the shake, import and automatic paths are byte-for-byte unaffected.
     */
    fun prepareScreenshot(bitmap:Bitmap,maxLongestSide:Int=DEFAULT_LONGEST_SIDE,quality:Int=DEFAULT_JPEG_QUALITY):ByteArray {
        if (bitmap.isRecycled || bitmap.width < 1 || bitmap.height < 1) throw RecognitionException("截图已失效，请重新截图")
        require(maxLongestSide > 0) { "maxLongestSide must be positive" }
        require(quality in 1..100) { "quality must be in 1..100" }
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > maxLongestSide) Bitmap.createScaledBitmap(bitmap,
            maxOf(1, bitmap.width * maxLongestSide / longest), maxOf(1, bitmap.height * maxLongestSide / longest), true) else bitmap
        return try {
            val bytes = ByteArrayOutputStream().use { stream ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, stream)) throw RecognitionException("截图处理失败，请重试")
                stream.toByteArray()
            }
            if (bytes.size > 5 * 1024 * 1024) throw RecognitionException("图片过大，请裁剪后重试")
            bytes
        } finally { if (scaled !== bitmap) scaled.recycle() }
    }

    companion object {
        /** Previous fixed limit; kept as the default so existing callers are unchanged. */
        const val DEFAULT_LONGEST_SIDE = 1800
        const val DEFAULT_JPEG_QUALITY = 88
    }
}
