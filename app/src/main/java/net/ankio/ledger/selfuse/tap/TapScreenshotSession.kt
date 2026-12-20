package net.ankio.ledger.selfuse.tap

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.CaptureProcessor
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.core.CapturePrivacy
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.PaymentPage
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.RecognitionBackend
import net.ankio.ledger.ocr.RecognitionException
import net.ankio.ledger.ocr.RecognitionResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One back-tap screenshot session: foreground application window -> takeScreenshotOfWindow()
 * -> HardwareBuffer -> Bitmap -> OcrClient.prepareScreenshot -> tasks.create(Source.IMAGE,
 * "tap:<pkg>") -> CaptureProcessor.processPrepared(...) -> normal ledger ingest.
 *
 * This is the "screenshot smart import" pipeline (Source.IMAGE, origin tap:<pkg>), not the
 * shake path: it never enters the shake capture entry or page monitor, uses no shake runtime
 * state, and never reads the shake channel's enabled flag.
 *
 * It takes exactly one screenshot per trigger (4 s timeout, no retry/polling), is guarded by
 * an AtomicBoolean plus a 1.5 s SystemClock.elapsedRealtime() cooldown, and skips pages that
 * CapturePrivacy.sensitive() classifies as password/verification pages.
 */
object TapScreenshotSession {
    private const val COOLDOWN_MS = 1_500L
    private const val SCREENSHOT_TIMEOUT_MS = 4_000L
    /**
     * Privacy scan budget. The gate only needs positive evidence (editable/password node,
     * sensitive activity name, sensitive label), and real payment detail pages expose about a
     * hundred nodes, so 200 covers a first screenful while halving the old 400-node walk.
     */
    private const val MAX_SCAN_NODES = 200
    /** First-screenful checkpoint for the sensitive-label short-circuit. */
    private const val EARLY_SENSITIVE_CHECK_NODES = 60
    /**
     * Back-tap submits a smaller image than the 1800 px default: (1280/1800)^2 is about half
     * the pixels for detection. The 1800 default is untouched for shake, import and automatic
     * capture. 1280 was chosen after the three-tier accuracy comparison recorded in
     * 花有谱自用版_开发总文档.md §13; any amount/order-number difference forces a rollback.
     */
    private const val TAP_LONGEST_SIDE = 1280
    /** Back-tap only supplements expenses; income stays a deliberate manual action. */
    internal const val EXPENSE_ONLY_MESSAGE = "敲一敲只记录支出，收入请手动记账或导入截图"

    private val busy = AtomicBoolean(false)
    @Volatile private var lastTriggerAtMs = 0L
    @Volatile private var acceptedAtElapsedMs = 0L
    /**
     * Why the most recent `trigger()` call was refused (empty when accepted). Recorded by
     * TapGestureMonitor into the tap diagnostics ring so "it vibrated but nothing happened"
     * can be explained instead of guessed.
     */
    @Volatile var lastRejectReason: String = ""
        private set

    private class SensitiveContentException : Exception()

    private data class Target(val windowId: Int, val packageName: String, val blocked: Boolean)

    private data class PageScan(
        val texts: List<String>,
        val classNames: List<String>,
        val editable: Boolean,
        val clipped: Boolean,
        /** Positive sensitive evidence found in the first screenful; short-circuits the walk. */
        val earlySensitive: Boolean = false,
    )

    /** Entry point used by TapGestureMonitor. Returns true when this trigger was accepted. */
    fun trigger(service: ScreenCaptureService): Boolean {
        val app = service.ledger
        if (!app.tapRecognition.enabled) {
            lastRejectReason = "disabled"
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (lastTriggerAtMs != 0L && now - lastTriggerAtMs < COOLDOWN_MS) {
            lastRejectReason = "cooldown"
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            lastRejectReason = "busy"
            return false
        }
        lastRejectReason = ""
        lastTriggerAtMs = now
        acceptedAtElapsedMs = now
        app.scope.launch(Dispatchers.Main.immediate) {
            try { run(service) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
            finally { busy.set(false) }
        }
        return true
    }

    fun trigger(): Boolean = ScreenCaptureService.current?.let(::trigger) ?: false

    /** The screenshot -> OCR -> CaptureProcessor part; exposed for the instrumented regression. */
    suspend fun processImage(
        app: LedgerApp,
        bitmap: Bitmap,
        packageName: String,
        client: OcrClient = app.recognizer,
        taskId: Long = 0L,
    ): IngestResult {
        val image = withContext(Dispatchers.Default) { client.prepareScreenshot(bitmap, TAP_LONGEST_SIDE) }
        val actualTask = if (taskId > 0L) taskId else app.tasks.create(Source.IMAGE, "tap:$packageName")
        val generation = app.recognitionSession.generation
        val guarded = OcrClient(app, RecognitionBackend { submitted, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin ->
            val result = client.recognizePrepared(
                image = submitted,
                onPrepared = onPrepared,
                stillAllowed = stillAllowed,
                livePaymentAt = livePaymentAt,
                expenseOnly = expenseOnly,
                origin = origin,
            )
            if (isSensitiveText(result.rawText)) throw SensitiveContentException()
            // Back-tap is an expense supplement only. Do not borrow the expenseOnly flag:
            // it also drives manualCapture/agreedAmount inside the shared parser, so
            // reusing it here would change amount parsing for every path. Filtering at
            // this seam keeps the core parser untouched and makes the skip explicit.
            if (result.bill?.direction == Direction.INCOME)
                RecognitionResult(result.rawText, null, skipReason = EXPENSE_ONLY_MESSAGE)
            else result
        })
        return CaptureProcessor(app, guarded).processPrepared(
            image, Source.IMAGE, "tap:$packageName", actualTask,
        ) { app.tasks.exists(actualTask) && app.recognitionSession.generation == generation }
    }

    private suspend fun run(service: ScreenCaptureService) {
        val app = service.ledger
        if (!app.tapRecognition.enabled || ScreenCaptureService.current !== service || !isAwake(service)) {
            TapGestureMonitor.noteInspect("aborted", "disabledOrNotAwake")
            return
        }
        val acceptedAt = acceptedAtElapsedMs
        val runStart = SystemClock.elapsedRealtime()
        // 「指定应用」gate: only the apps chosen on that page may start a screenshot. Other
        // apps are refused silently: no feedback, no vibration, no task. The check happens
        // here (main thread) because it reads the focused window, and before the progress
        // carrier so an unselected app never sees a hint.
        val foreground = focusedPackage(service)
        if (foreground == null || foreground !in app.tapRecognition.packages) {
            TapGestureMonitor.noteContextRejected(foreground ?: "unknown")
            return
        }
        // Show the same progress carrier immediately, before the privacy tree walk can add latency.
        service.showQueuedFeedback("正在获取账单截图…", true, null)
        val target = inspectTarget(service)
        val inspectMs = SystemClock.elapsedRealtime() - runStart
        if (target == null) {
            TapGestureMonitor.noteInspect("none", foreground)
            feedback(service, "请打开单笔账单详情后，连击手机背面三次")
            return
        }
        if (target.blocked) {
            TapGestureMonitor.noteInspect("blocked", target.packageName)
            feedback(service, "当前页面可能包含密码或验证码，已取消截图")
            return
        }
        // The window may have changed between the gate above and the privacy walk.
        if (target.packageName !in app.tapRecognition.packages) {
            TapGestureMonitor.noteContextRejected(target.packageName)
            return
        }
        // Passed every gate: record the accepted trigger and buzz the confirmation.
        TapGestureMonitor.confirmAccepted(service, target.packageName)
        TapGestureMonitor.noteInspect("target", target.packageName)
        val taskId = app.tasks.create(Source.IMAGE, "tap:${target.packageName}")
        // Bind the trigger's waveform capture to the task, so cleaning up an "invalid bill"
        // row also removes the raw motion recorded around it.
        TapGestureMonitor.attachTask(taskId)
        // One read-modify-write for the three creation-time fields; three separate writes of
        // the same row used to cost measurable time immediately after the trigger.
        app.tasks.diagnoseAll(taskId, linkedMapOf(
            "trigger" to "tap:${target.packageName}",
            "window" to "${target.packageName}; id=${target.windowId}; tap=true",
            "stage" to "screenshot",
        ))
        app.changed()
        val taskCreated = SystemClock.elapsedRealtime()
        var bitmap: Bitmap? = null
        try {
            val shotStart = SystemClock.elapsedRealtime()
            bitmap = takeScreenshot(service, target.windowId)
            val shotMs = SystemClock.elapsedRealtime() - shotStart
            service.showQueuedFeedback("正在识别…", true, null)
            val recognizeStart = SystemClock.elapsedRealtime()
            val result = processImage(app, bitmap, target.packageName, app.recognizer, taskId)
            val recognizeMs = SystemClock.elapsedRealtime() - recognizeStart
            val message = app.tasks.message(taskId).orEmpty()
            app.tasks.diagnose(taskId, "timing",
                "dispatch_ms=${runStart - acceptedAt}; inspect_ms=$inspectMs; task_ms=${taskCreated - runStart - inspectMs}; " +
                    "screenshot_ms=$shotMs; recognize_ms=$recognizeMs; total_ms=${SystemClock.elapsedRealtime() - runStart}")
            if (message.isNotBlank()) {
                // Same feedback carrier as the shake path: native live update or result card,
                // plus the record link so a successful result card can open its saved bill.
                val recordId = if (message.startsWith("已记账 ¥")) app.tasks.recordId(taskId) else null
                service.showQueuedFeedback(message, false, recordId)
            }
            app.changed()
        } catch (sensitive: SensitiveContentException) {
            // Do not keep the picture or the task for a password/verification page.
            app.tasks.delete(taskId)
            app.changed()
            feedback(service, "检测到密码或验证码，已取消识别并丢弃截图")
        } catch (cancelled: CancellationException) {
            app.tasks.update(taskId, "CANCELLED", "识别已停止，未新增账单")
            app.changed()
            throw cancelled
        } catch (error: Exception) {
            val message = (error as? RecognitionException)?.userMessage ?: "识别失败，请重试"
            app.tasks.update(taskId, "FAILED", message)
            app.changed()
            feedback(service, message)
        } finally {
            bitmap?.recycle()
        }
    }

    private fun isAwake(service: ScreenCaptureService): Boolean {
        val power = service.getSystemService(PowerManager::class.java)
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked == false
    }

    /**
     * Package of the focused (or else active) application window, the same window
     * inspectTarget() will pick. Null when there is no application window or it cannot be read.
     */
    private fun focusedPackage(service: ScreenCaptureService): String? {
        val windows: List<AccessibilityWindowInfo> = try { service.windows } catch (_: Exception) { return null }
        try {
            val candidates = windows.filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode
            }
            val chosen = candidates.filter { it.isFocused }.maxByOrNull { it.layer }
                ?: candidates.filter { it.isActive }.maxByOrNull { it.layer }
                ?: return null
            val root: AccessibilityNodeInfo = try {
                if (Build.VERSION.SDK_INT >= 33) chosen.getRoot(0) else chosen.root
            } catch (_: Exception) { null } ?: return null
            val name = root.packageName?.toString().orEmpty()
            root.recycle()
            return name.takeIf { it.isNotBlank() }
        } finally {
            windows.forEach { runCatching { it.recycle() } }
        }
    }

    private fun inspectTarget(service: ScreenCaptureService): Target? {
        val windows: List<AccessibilityWindowInfo> = try { service.windows } catch (_: Exception) { return null }
        try {
            val candidates = windows.filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode
            }
            val chosen = candidates.filter { it.isFocused }.maxByOrNull { it.layer }
                ?: candidates.filter { it.isActive }.maxByOrNull { it.layer }
                ?: return null
            val root: AccessibilityNodeInfo = try {
                if (Build.VERSION.SDK_INT >= 33) chosen.getRoot(0) else chosen.root
            } catch (_: Exception) { null } ?: return null
            val pkg = root.packageName?.toString().orEmpty()
            if (!CapturePrivacy.manualPackageAllowed(pkg)) {
                root.recycle()
                return null
            }
            val scan = scanPage(root)
            val page = PaymentPage(
                packageName = pkg,
                windowId = chosen.id,
                activity = (chosen.title?.toString().orEmpty() + " " + scan.classNames.joinToString(" ")).trim(),
                texts = scan.texts,
                editable = scan.editable,
            )
            // A truncated scan is not a positive sensitive signal: permission pages have
            // editable/password nodes or sensitive words. Treating every large tree as
            // sensitive would block ordinary payment detail pages.
            // scan.earlySensitive is only set on positive evidence (a sensitive label already
            // seen), which sensitive() would have reported anyway after the full walk.
            return Target(chosen.id, pkg, scan.earlySensitive || CapturePrivacy.sensitive(page))
        } finally {
            windows.forEach { runCatching { it.recycle() } }
        }
    }

    /** Bounded tree read only for the privacy gate; it never requires texts.any to be true. */
    private fun scanPage(root: AccessibilityNodeInfo): PageScan {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        val texts = mutableListOf<String>()
        val classNames = mutableListOf<String>()
        var editable = false
        var earlySensitive = false
        var count = 0
        var chars = 0
        var clipped = false
        try {
            while (queue.isNotEmpty()) {
                val (node, depth) = queue.removeFirst()
                try {
                    count++
                    // The privacy gate needs only the first screenful: real bill detail pages
                    // expose about a hundred nodes. A lower cap shortens the walk right after
                    // the trigger without removing any positive signal we relied on.
                    if (count > MAX_SCAN_NODES || depth > 64) { clipped = true; break }
                    if (node.isVisibleToUser) {
                        if (node.isEditable || node.isPassword) { editable = true; break }
                        listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).distinct().forEach { text ->
                            chars += text.length
                            if (text.isNotBlank() && text.length <= 2048) texts.add(text)
                        }
                        node.className?.toString()?.takeIf { it.isNotBlank() }?.let { classNames.add(it) }
                    }
                    if (chars > 16000) { clipped = true; break }
                    // Short-circuit on a sensitive label as soon as the first screenful is in:
                    // the same label list decides the final verdict, so stopping here cannot
                    // miss a page the full walk would have blocked.
                    if (count == EARLY_SENSITIVE_CHECK_NODES && hasSensitiveLabel(texts)) {
                        earlySensitive = true
                        break
                    }
                    val children = node.childCount.coerceAtMost(80)
                    for (i in 0 until children) node.getChild(i)?.let { queue.add(it to depth + 1) }
                    if (node.childCount > 80) clipped = true
                } finally {
                    node.recycle()
                }
            }
        } finally {
            queue.forEach { runCatching { it.first.recycle() } }
        }
        return PageScan(texts, classNames, editable, clipped, earlySensitive)
    }

    /** Text-only subset of CapturePrivacy.sensitive(), used for the early short-circuit. */
    private fun hasSensitiveLabel(texts: List<String>): Boolean =
        texts.isNotEmpty() && CapturePrivacy.sensitive(PaymentPage("", 0, "", texts, false))

    private fun isSensitiveText(rawText: String): Boolean =
        rawText.isNotBlank() && CapturePrivacy.sensitive(PaymentPage("", 0, "", listOf(rawText), false))

    private suspend fun takeScreenshot(service: ScreenCaptureService, windowId: Int): Bitmap {
        val bitmap = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine<Bitmap> { continuation ->
                val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val image = try {
                            Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let { hardware ->
                                try { hardware.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware.recycle() }
                            }
                        } catch (_: Exception) { null } finally { buffer.close() }
                        if (!continuation.isActive) { image?.recycle(); return }
                        if (image == null) continuation.resumeWithException(RecognitionException("无法读取截图，请尝试导入截图"))
                        else continuation.resume(image) { _, value, _ -> value.recycle() }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (!continuation.isActive) return
                        continuation.resumeWithException(RecognitionException(
                            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                                "当前页面禁止截图，请用 + → 导入截图"
                            else "当前页面无法截图（系统代码 $errorCode），请尝试导入截图"
                        ))
                    }
                }
                try {
                    if (Build.VERSION.SDK_INT >= 34) service.takeScreenshotOfWindow(windowId, service.mainExecutor, callback)
                    else service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, callback)
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(RecognitionException("无法获取截图，请检查无障碍状态"))
                }
            }
        }
        return bitmap ?: throw RecognitionException("系统截图响应超时，请重试")
    }

    private fun feedback(service: ScreenCaptureService, message: String) {
        runCatching { service.showQueuedFeedback(message, false, null) }
    }
}
