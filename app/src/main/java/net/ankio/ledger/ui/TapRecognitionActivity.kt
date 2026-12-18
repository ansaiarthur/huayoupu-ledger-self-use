package net.ankio.ledger.ui

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.ledger

/**
 * Exported launcher entry for back-tap recognition.
 *
 * In RegiStar: 敲击手机背面 -> 连击3次 -> 启动应用程序 -> 敲击识别.
 * The activity has no UI. It reuses the same screenshot-OCR path as the shake gesture by
 * calling ScreenCaptureService.captureOnShake() from onCreate. As with 摇一摇识别, the
 * screenshot OCR authorization must already be enabled.
 */
class TapRecognitionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = ScreenCaptureService.current
        when {
            !ledger.channels.enabled(ChannelSettings.Channel.OCR) ->
                Toast.makeText(this, "请先开启「摇一摇识别」并完成截图识别授权", Toast.LENGTH_SHORT).show()
            service == null ->
                Toast.makeText(this, "页面识别服务未连接，请检查「摇一摇识别」的无障碍授权", Toast.LENGTH_SHORT).show()
            else -> service.captureOnShake()
        }
        finish()
    }
}
