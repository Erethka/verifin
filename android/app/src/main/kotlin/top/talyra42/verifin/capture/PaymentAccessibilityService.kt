package top.talyra42.verifin.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.Locale

/**
 * 微信 / 支付宝统一支付采集服务（仅 github flavor 声明）。
 *
 * 两条确定性管线（纯本地离线，绝不落盘截图、绝不读取密码框、绝不联网）：
 * - 管线 A（准备页 → 收银台 → 自动返回）：
 *   覆盖微信发红包（LuckyMoneyNewPrepareUI）与微信个人转账（RemittanceUI / RemittanceBusiUI）。
 *   在准备页优先从无障碍提取金额与收款人；只要无障碍提不到金额（无论节点树为空还是部分屏蔽），
 *   统一使用裁剪后的纯内存离线中文 ML Kit OCR（仅取屏幕 6%～58% 区域，天然排除状态栏与软键盘）。
 *   进入收银台（UIPageFragmentActivity）后若自动关闭退回聊天页则弹灵动岛确认；
 *   若取消支付停留在准备页超过 1.3 秒则自动复位，绝不误弹。
 * - 管线 B（支付结果页直采）：
 *   覆盖微信扫码/商户/小程序付款、微信领红包/收款详情页、以及支付宝付款/转账成功页。
 *   无障碍优先，未命中且非密码/历史账单页时使用裁去状态栏（顶部 6%）的内存离线 OCR 兜底。
 */
class PaymentAccessibilityService : AccessibilityService() {

    private data class PendingFlowDraft(
        val kind: String, // "red_packet" | "transfer"
        val amountCents: Long,
        val merchant: String,
        val createdAtMs: Long,
        var enteredCashierAtMs: Long = 0L,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var pendingScan: Runnable? = null
    private var cancelCheckTask: Runnable? = null
    private var preparePollTask: Runnable? = null

    private var currentClassName: String = ""
    private var pendingDraft: PendingFlowDraft? = null
    private var prepareEnteredAtMs: Long = 0L
    private var lastPrepareScanAtMs: Long = 0L
    private var lastPrepareOcrAtMs: Long = 0L
    private var lastMatchedAtMs: Long = 0L
    private var lastOcrAtMs: Long = 0L
    private var ocrInFlight: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != PaymentBillParser.PKG_WECHAT && pkg != PaymentBillParser.PKG_ALIPAY) {
            return
        }
        if (!CapturePrefs.isPackageCaptureEnabled(this, pkg)) {
            return
        }

        val eventType = event.eventType
        val isPrepareNow = pkg == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(currentClassName)
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            !(isPrepareNow && eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
        ) {
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString().orEmpty()
            if (isTrackableActivityClass(cls)) {
                val prevClass = currentClassName
                currentClassName = cls
                handleActivityTransition(pkg, prevClass, cls)
            }
        }

        // ---- 管线 A：微信发红包 / 转账准备页 ----
        if (pkg == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(currentClassName)) {
            val now = System.currentTimeMillis()
            if (now - lastPrepareScanAtMs >= 80L) {
                lastPrepareScanAtMs = now
                try {
                    val prepareTexts = collectVisibleNonPasswordTexts(pkg)
                    val extracted = updatePendingDraftFromPreparePage(
                        activityClass = currentClassName,
                        texts = prepareTexts,
                        now = now,
                        sourceTag = "a11y",
                    )
                    // 关键修复：无论无障碍节点为空（发红包页）还是只有标题/返回按钮（转账页），
                    // 只要无障碍没提取出金额，就统一启动裁剪后的内存离线 OCR！
                    if (!extracted &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        !ocrInFlight &&
                        !isDraftInCashierWindow(now)
                    ) {
                        schedulePrepareOcr(currentClassName)
                    }
                } catch (_: Exception) {
                    // ignore
                }
            }
            return
        }

        // 双保险：若已从收银台回到聊天页，确保完成态草稿立即触发灵动岛。
        if (pkg == PaymentBillParser.PKG_WECHAT && isWechatChatClass(currentClassName)) {
            maybeFireCompletedDraftOnChatReturn(currentClassName, currentClassName)
        }

        // ---- 管线 B：结果页直采（350ms 防抖等待页面渲染完整）----
        pendingScan?.let { handler.removeCallbacks(it) }
        val snapshotClass = currentClassName
        val task = Runnable { scanActiveWindows(pkg, snapshotClass) }
        pendingScan = task
        handler.postDelayed(task, DEBOUNCE_MS)
    }

    private fun handleActivityTransition(pkg: String, prevClass: String, nextClass: String) {
        if (pkg != PaymentBillParser.PKG_WECHAT) return
        val now = System.currentTimeMillis()
        val draft = pendingDraft

        // 0. 进入准备页（发红包 / 转账输入页）
        if (isWechatPrepareClass(nextClass)) {
            if (draft != null && draft.enteredCashierAtMs > 0L) {
                // 从收银台回到准备页：
                // - 付款成功时微信会在 ~100-500ms 内自动关闭准备页回到聊天页；
                // - 用户点取消时会停留在准备页。若 1.3s 后仍在准备页，则判定为取消并复位！
                scheduleCancelCheck()
            } else {
                cancelCancelCheck()
                prepareEnteredAtMs = now
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !ocrInFlight) {
                    schedulePrepareOcr(nextClass)
                }
            }
            return
        }

        // 1. 进入微信收银台（UIPageFragmentActivity / WalletPayUI）
        if (isWechatCashierClass(nextClass)) {
            cancelPreparePoll()
            cancelCancelCheck()
            if (draft != null && now - draft.createdAtMs <= DRAFT_TTL_MS) {
                if (draft.enteredCashierAtMs == 0L) {
                    draft.enteredCashierAtMs = now
                }
            } else if (isWechatPrepareClass(prevClass)) {
                AutoCaptureRuntime.recordDiagnosticInfo(
                    context = this,
                    packageName = pkg,
                    status = "ignored",
                    reason = "prepare_amount_missing:${shortClassName(prevClass)}",
                    rawSummary = "entered ${shortClassName(nextClass)} without draft amount",
                )
            }
            return
        }

        // 2. 离开收银台 / 准备页回到聊天主界面 → 若刚走完收银台验证则立刻弹灵动岛确认
        if (isWechatChatClass(nextClass)) {
            cancelPreparePoll()
            cancelCancelCheck()
            maybeFireCompletedDraftOnChatReturn(prevClass, nextClass)
        }
    }

    private fun scheduleCancelCheck() {
        cancelCancelCheck()
        val task = Runnable {
            if (isWechatPrepareClass(currentClassName)) {
                val d = pendingDraft
                if (d != null && d.enteredCashierAtMs > 0L) {
                    // 用户在收银台点取消后停留在了准备页，清掉收银台标记，避免后续按返回键误弹。
                    d.enteredCashierAtMs = 0L
                    prepareEnteredAtMs = System.currentTimeMillis()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !ocrInFlight) {
                        schedulePrepareOcr(currentClassName)
                    }
                }
            }
        }
        cancelCheckTask = task
        handler.postDelayed(task, CANCEL_DETECT_MS)
    }

    private fun cancelCancelCheck() {
        cancelCheckTask?.let { handler.removeCallbacks(it) }
        cancelCheckTask = null
    }

    private fun cancelPreparePoll() {
        preparePollTask?.let { handler.removeCallbacks(it) }
        preparePollTask = null
    }

    private fun maybeFireCompletedDraftOnChatReturn(prevClass: String, nextClass: String) {
        val now = System.currentTimeMillis()
        val draft = pendingDraft ?: return
        if (draft.enteredCashierAtMs <= 0L) return
        if (now - draft.enteredCashierAtMs < MIN_CASHIER_STAY_MS) {
            pendingDraft = null
            return
        }
        if (now - draft.enteredCashierAtMs > DRAFT_TTL_MS) {
            pendingDraft = null
            return
        }
        pendingDraft = null
        // 严格手动确认：仅弹出灵动岛胶囊，点「✓ 确认」才记账。
        val bill = ParsedPaymentBill(
            amountCents = draft.amountCents,
            type = "expense",
            merchant = draft.merchant,
            payChannel = "微信零钱",
            sourceApp = PaymentBillParser.SOURCE_WECHAT,
            sourceLabel = "微信",
            channel = PaymentBillParser.CHANNEL_ACCESSIBILITY,
            timestampMs = now,
            rawSummary = "[流程:${draft.kind}] ${shortClassName(prevClass)} -> ${shortClassName(nextClass)} · ¥${String.format(Locale.US, "%.2f", draft.amountCents / 100.0)}",
        )
        if (AutoCaptureRuntime.presentParsedBill(this, bill)) {
            lastMatchedAtMs = now
        }
    }

    private fun isDraftInCashierWindow(now: Long): Boolean {
        val existing = pendingDraft ?: return false
        return existing.enteredCashierAtMs > 0L && now - existing.enteredCashierAtMs < 20_000L
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun schedulePrepareOcr(activityClass: String) {
        cancelPreparePoll()
        val now = System.currentTimeMillis()
        val delay = if (now - lastPrepareOcrAtMs >= PREPARE_OCR_COOLDOWN_MS) {
            PREPARE_OCR_DEBOUNCE_MS
        } else {
            (PREPARE_OCR_COOLDOWN_MS - (now - lastPrepareOcrAtMs)).coerceAtLeast(200L)
        }
        val task = Runnable {
            val t = System.currentTimeMillis()
            if (!isWechatPrepareClass(currentClassName) ||
                ocrInFlight ||
                isDraftInCashierWindow(t)
            ) {
                return@Runnable
            }
            runPreparePageOcr(activityClass)
        }
        preparePollTask = task
        handler.postDelayed(task, delay)
    }

    /**
     * 准备页（发红包 / 转账输入页）纯内存裁剪离线 OCR：
     * - 仅裁取屏幕垂直 6%～58% 区域（自动剔除顶部状态栏时间/电量与底部数字键盘）；
     * - 绝不保存文件，识别完立即 recycle bitmap。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun runPreparePageOcr(activityClass: String) {
        ocrInFlight = true
        lastPrepareOcrAtMs = System.currentTimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val cropped = extractCroppedBitmap(screenshot, topRatio = 0.06f, bottomRatio = 0.58f)
                        if (cropped == null) {
                            ocrInFlight = false
                            return
                        }
                        val image = InputImage.fromBitmap(cropped, 0)
                        val recognizer = TextRecognition.getClient(
                            ChineseTextRecognizerOptions.Builder().build(),
                        )
                        recognizer.process(image)
                            .addOnSuccessListener { visionText ->
                                val lines = visionText.textBlocks.flatMap { block ->
                                    block.lines.map { it.text.trim() }
                                }.filter { it.isNotEmpty() }
                                val now = System.currentTimeMillis()
                                val alreadyInCashier = isWechatCashierClass(currentClassName)
                                val updated = updatePendingDraftFromPreparePage(
                                    activityClass = activityClass,
                                    texts = lines,
                                    now = now,
                                    sourceTag = "ocr",
                                )
                                // 如果 OCR 返回瞬间用户刚点进收银台，自动补打 enteredCashierAtMs。
                                if (updated && alreadyInCashier) {
                                    pendingDraft?.let { d ->
                                        if (d.enteredCashierAtMs == 0L) {
                                            d.enteredCashierAtMs = now
                                        }
                                    }
                                }
                            }
                            .addOnCompleteListener {
                                cropped.recycle()
                                try {
                                    recognizer.close()
                                } catch (_: Exception) {
                                    // ignore
                                }
                                ocrInFlight = false
                                // 仍停留在准备页期间继续轻量轮询最新金额（离开准备页或超 30s 自动停）。
                                val nowAfter = System.currentTimeMillis()
                                if (isWechatPrepareClass(currentClassName) &&
                                    !isDraftInCashierWindow(nowAfter) &&
                                    nowAfter - prepareEnteredAtMs < PREPARE_POLL_MAX_MS
                                ) {
                                    schedulePrepareOcr(currentClassName)
                                }
                            }
                    }

                    override fun onFailure(errorCode: Int) {
                        ocrInFlight = false
                    }
                },
            )
        } catch (_: Exception) {
            ocrInFlight = false
        }
    }

    private fun scanActiveWindows(expectedPackage: String, activityClass: String) {
        try {
            val texts = collectVisibleNonPasswordTexts(expectedPackage)
            val now = System.currentTimeMillis()

            if (expectedPackage == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(activityClass)) {
                return
            }

            val inPayPage = isPaymentActivityClass(activityClass)
            val hasCandidateKeyword = looksLikePaymentCandidate(texts)

            // 普通聊天页/首页静默跳过，保护隐私且不刷诊断日志。
            if (!inPayPage && !hasCandidateKeyword) {
                return
            }

            val shortCls = shortClassName(activityClass)
            val outcome = PaymentBillParser.parseAccessibilityNodes(expectedPackage, texts, now)
            when (outcome) {
                is ParseOutcome.Matched -> {
                    pendingDraft = null
                    lastMatchedAtMs = now
                    AutoCaptureRuntime.handleAccessibilityOutcome(
                        context = this,
                        packageName = expectedPackage,
                        outcome = outcome,
                        logIgnored = inPayPage,
                        classHint = shortCls,
                    )
                    return
                }
                is ParseOutcome.Ignored -> {
                    if (inPayPage) {
                        val shouldTryOcr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            !outcome.reason.startsWith("blocked_keyword:") &&
                            !ocrInFlight &&
                            now - lastOcrAtMs >= RESULT_OCR_COOLDOWN_MS &&
                            now - lastMatchedAtMs >= 5_000L
                        if (shouldTryOcr) {
                            runResultPageOcrFallback(expectedPackage, shortCls, texts)
                        } else {
                            AutoCaptureRuntime.handleAccessibilityOutcome(
                                context = this,
                                packageName = expectedPackage,
                                outcome = outcome,
                                logIgnored = true,
                                classHint = shortCls,
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // 窗口切换瞬间节点可能失效，安全忽略。
        }
    }

    /**
     * 更新准备页草稿。返回是否成功提取出有效正金额。
     */
    private fun updatePendingDraftFromPreparePage(
        activityClass: String,
        texts: List<String>,
        now: Long,
        sourceTag: String,
    ): Boolean {
        if (isDraftInCashierWindow(now)) return true
        val cents = PaymentBillParser.extractDraftAmountCents(texts) ?: return false
        val isRedPacket = activityClass.contains("LuckyMoney", ignoreCase = true)
        val kind = if (isRedPacket) "red_packet" else "transfer"
        val merchant = if (isRedPacket) {
            "微信红包"
        } else {
            val peer = PaymentBillParser.extractTransferPeer(texts)
            if (peer != null) "转账给 $peer" else "微信转账"
        }

        val prev = pendingDraft
        val changed = prev == null || prev.kind != kind || prev.amountCents != cents || prev.merchant != merchant
        pendingDraft = PendingFlowDraft(
            kind = kind,
            amountCents = cents,
            merchant = merchant,
            createdAtMs = now,
        )
        if (changed) {
            AutoCaptureRuntime.recordDiagnosticInfo(
                context = this,
                packageName = PaymentBillParser.PKG_WECHAT,
                status = "ignored",
                reason = "draft_ready:$kind/$sourceTag",
                rawSummary = "$merchant · ¥${String.format(Locale.US, "%.2f", cents / 100.0)}",
            )
        }
        return true
    }

    /**
     * 收集目标应用所有可见应用窗口中的非密码文本（遇到 isPassword 仅跳过该节点及其子树）。
     */
    private fun collectVisibleNonPasswordTexts(expectedPackage: String): List<String> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        rootInActiveWindow?.let { root ->
            val rootPkg = root.packageName?.toString()
            if (rootPkg == null || rootPkg == expectedPackage) {
                roots.add(root)
            }
        }
        try {
            val allWindows: List<AccessibilityWindowInfo> = windows ?: emptyList()
            for (win in allWindows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = win.root ?: continue
                if (root.packageName?.toString() == expectedPackage && !roots.contains(root)) {
                    roots.add(root)
                }
            }
        } catch (_: Exception) {
            // 部分机型限制 windows 遍历时回落到 rootInActiveWindow。
        }

        val texts = ArrayList<String>(64)
        fun collect(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TREE_DEPTH || texts.size >= MAX_NODE_COUNT) {
                return
            }
            if (node.isPassword) {
                return
            }
            if (!node.isVisibleToUser) {
                return
            }
            val t = node.text?.toString()?.trim()
            if (!t.isNullOrEmpty() && t.length <= 120) {
                texts.add(t)
            }
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc.length <= 120 && desc != t) {
                texts.add(desc)
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (texts.size >= MAX_NODE_COUNT) break
                collect(node.getChild(i), depth + 1)
            }
        }

        for (root in roots) {
            collect(root, 0)
        }
        return texts.distinct()
    }

    /**
     * 支付结果页（管线 B）纯内存离线中文 OCR 兜底：
     * - 自动裁去顶部 6% 状态栏，避免黑屏密码页把时间/电量/网速识成噪音；
     * - FLAG_SECURE 密码页在裁去状态栏后识别出 0 行文本，直接记录 secure_window_skipped。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun runResultPageOcrFallback(
        expectedPackage: String,
        classHint: String,
        a11yTexts: List<String>,
    ) {
        ocrInFlight = true
        lastOcrAtMs = System.currentTimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val cropped = extractCroppedBitmap(screenshot, topRatio = 0.06f, bottomRatio = 0.94f)
                        if (cropped == null) {
                            ocrInFlight = false
                            return
                        }
                        val image = InputImage.fromBitmap(cropped, 0)
                        val recognizer = TextRecognition.getClient(
                            ChineseTextRecognizerOptions.Builder().build(),
                        )
                        recognizer.process(image)
                            .addOnSuccessListener { visionText ->
                                if (isWechatChatClass(currentClassName)) {
                                    return@addOnSuccessListener
                                }
                                val ocrLines = visionText.textBlocks.flatMap { block ->
                                    block.lines.map { it.text.trim() }
                                }.filter { it.isNotEmpty() }

                                // 裁去状态栏后若完全无文字，说明是 FLAG_SECURE 安全窗口（密码页）
                                if (ocrLines.isEmpty() && a11yTexts.isEmpty()) {
                                    AutoCaptureRuntime.recordDiagnosticInfo(
                                        context = this@PaymentAccessibilityService,
                                        packageName = expectedPackage,
                                        status = "ignored",
                                        reason = "secure_window_skipped ($classHint)",
                                        rawSummary = "",
                                    )
                                    return@addOnSuccessListener
                                }

                                val merged = (ocrLines + a11yTexts).distinct()
                                val outcome = PaymentBillParser.parseAccessibilityNodes(
                                    packageName = expectedPackage,
                                    rawNodes = merged,
                                    timestampMs = System.currentTimeMillis(),
                                )
                                if (outcome is ParseOutcome.Matched) {
                                    pendingDraft = null
                                    lastMatchedAtMs = System.currentTimeMillis()
                                }
                                AutoCaptureRuntime.handleAccessibilityOutcome(
                                    context = this@PaymentAccessibilityService,
                                    packageName = expectedPackage,
                                    outcome = outcome,
                                    logIgnored = true,
                                    classHint = "$classHint/ocr",
                                )
                            }
                            .addOnFailureListener {
                                AutoCaptureRuntime.recordDiagnosticInfo(
                                    context = this@PaymentAccessibilityService,
                                    packageName = expectedPackage,
                                    status = "ignored",
                                    reason = "ocr_failed:$classHint",
                                    rawSummary = a11yTexts.take(12).joinToString(" | ").take(180),
                                )
                            }
                            .addOnCompleteListener {
                                cropped.recycle()
                                try {
                                    recognizer.close()
                                } catch (_: Exception) {
                                    // ignore
                                }
                                ocrInFlight = false
                            }
                    }

                    override fun onFailure(errorCode: Int) {
                        ocrInFlight = false
                        AutoCaptureRuntime.recordDiagnosticInfo(
                            context = this@PaymentAccessibilityService,
                            packageName = expectedPackage,
                            status = "ignored",
                            reason = "ocr_denied_$errorCode:$classHint",
                            rawSummary = a11yTexts.take(12).joinToString(" | ").take(180),
                        )
                    }
                },
            )
        } catch (_: Exception) {
            ocrInFlight = false
        }
    }

    /**
     * 将系统截图按垂直比例裁剪为可识别的软件 Bitmap 并立即释放底层 HardwareBuffer。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun extractCroppedBitmap(
        screenshot: ScreenshotResult,
        topRatio: Float,
        bottomRatio: Float,
    ): Bitmap? {
        val hwBitmap = try {
            Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
        } catch (_: Exception) {
            null
        } finally {
            try {
                screenshot.hardwareBuffer.close()
            } catch (_: Exception) {
                // ignore
            }
        }
        if (hwBitmap == null) return null

        val soft = try {
            hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            null
        } finally {
            hwBitmap.recycle()
        }
        if (soft == null) return null

        val top = (soft.height * topRatio).toInt().coerceIn(0, soft.height - 1)
        val bottom = (soft.height * bottomRatio).toInt().coerceIn(top + 1, soft.height)
        val cropHeight = bottom - top
        if (cropHeight <= 0 || soft.width <= 0) {
            soft.recycle()
            return null
        }
        return try {
            val cropped = Bitmap.createBitmap(soft, 0, top, soft.width, cropHeight)
            soft.recycle()
            cropped
        } catch (_: Exception) {
            soft
        }
    }

    private fun isTrackableActivityClass(cls: String): Boolean {
        if (cls.isBlank()) return false
        if (cls.startsWith("android.widget.") || cls.startsWith("android.view.")) return false
        return cls.contains('.')
    }

    private fun isWechatPrepareClass(cls: String): Boolean =
        cls.contains("LuckyMoneyNewPrepareUI", ignoreCase = true) ||
            cls.contains("LuckyMoneyPrepareUI", ignoreCase = true) ||
            cls.endsWith(".RemittanceUI", ignoreCase = true) ||
            cls.contains("RemittanceBusiUI", ignoreCase = true)

    private fun isWechatCashierClass(cls: String): Boolean =
        cls.contains("UIPageFragmentActivity", ignoreCase = true) ||
            cls.contains("WalletPayUI", ignoreCase = true) ||
            cls.contains("PayUI", ignoreCase = true)

    private fun isWechatChatClass(cls: String): Boolean =
        cls.contains("Chatting", ignoreCase = true) ||
            cls.endsWith(".LauncherUI", ignoreCase = true)

    private fun isPaymentActivityClass(cls: String): Boolean {
        if (cls.isBlank() || isWechatChatClass(cls)) return false
        return PAYMENT_CLASS_HINTS.any { cls.contains(it, ignoreCase = true) }
    }

    private fun shortClassName(cls: String): String =
        cls.substringAfterLast('.').ifBlank { "unknown" }

    private fun looksLikePaymentCandidate(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val joined = texts.joinToString(" ")
        return CANDIDATE_KEYWORDS.any { joined.contains(it) }
    }

    override fun onInterrupt() {
        pendingScan?.let { handler.removeCallbacks(it) }
        pendingScan = null
        cancelPreparePoll()
        cancelCancelCheck()
    }

    override fun onDestroy() {
        isRunning = false
        pendingScan?.let { handler.removeCallbacks(it) }
        pendingScan = null
        cancelPreparePoll()
        cancelCancelCheck()
        pendingDraft = null
        super.onDestroy()
    }

    companion object {
        private const val DEBOUNCE_MS = 350L
        private const val PREPARE_OCR_DEBOUNCE_MS = 350L
        private const val PREPARE_OCR_COOLDOWN_MS = 1_000L
        private const val PREPARE_POLL_MAX_MS = 30_000L
        private const val CANCEL_DETECT_MS = 1_300L
        private const val RESULT_OCR_COOLDOWN_MS = 1_600L
        private const val MAX_TREE_DEPTH = 26
        private const val MAX_NODE_COUNT = 160
        private const val DRAFT_TTL_MS = 35_000L
        private const val MIN_CASHIER_STAY_MS = 1_000L

        private val PAYMENT_CLASS_HINTS = listOf(
            "UIPageFragmentActivity",
            "Wallet",
            "Remittance",
            "PayUI",
            "PayResult",
            "Cashier",
            "Trade",
            "OrderInfo",
            "LuckyMoneyNewDetailUI",
            "LuckyMoneyDetail",
            "MspContainerActivity",
            "FlyBirdWindowActivity",
            "AlipayCashier",
            "MiniPayActivity",
        )

        private val CANDIDATE_KEYWORDS = listOf(
            "支付成功",
            "付款成功",
            "交易成功",
            "转账成功",
            "支付完成",
            "付款完成",
            "收款成功",
            "已收款",
            "扣款成功",
            "已存入零钱",
            "已存入余额",
            "微信支付凭证",
            "确认收款",
            "待对方收款",
            "等待对方收款",
            "已发起转账",
            "已转账",
        )

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
