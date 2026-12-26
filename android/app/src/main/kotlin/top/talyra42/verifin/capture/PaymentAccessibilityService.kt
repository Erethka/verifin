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
 * 微信 / 支付宝支付页面采集服务（仅 github flavor 声明）。
 *
 * 采集策略（纯本地离线，不上传任何数据）：
 * 1. 仅监听 com.tencent.mm 与 com.eg.android.AlipayGphone；
 * 2. 遍历多窗口可见节点时跳过所有 isPassword 节点及其子树（绝不读取密码）；
 * 3. 对支付成功页 / 转账结果页直接规则解析；
 * 4. 对微信发红包 / 个人转账这类无独立成功页的流程，在准备页暂存金额，经收银台返回聊天页后弹灵动岛确认；
 * 5. Android 11+ 若支付专属页无障碍文本被自绘控件屏蔽，仅在非密码态做一次纯内存端上 ML Kit 中文 OCR 兜底。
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

    private var currentClassName: String = ""
    private var pendingDraft: PendingFlowDraft? = null
    private var lastPrepareScanAtMs: Long = 0L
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
        val isPrepare = pkg == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(currentClassName)
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            !(isPrepare && eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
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

        // 在发红包 / 转账准备页实时轻量抓取金额（80ms 节流，不等 350ms，避免用户点“塞钱进红包”太快被取消）。
        if (pkg == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(currentClassName)) {
            val now = System.currentTimeMillis()
            if (now - lastPrepareScanAtMs >= 80L) {
                lastPrepareScanAtMs = now
                try {
                    val prepareTexts = collectVisibleNonPasswordTexts(pkg)
                    updatePendingDraftFromPreparePage(currentClassName, prepareTexts, now)
                } catch (_: Exception) {
                    // ignore
                }
            }
            return
        }

        // 350ms 防抖：等支付页动画和金额数字渲染完整再采集。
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

        // 1. 从发红包/转账准备页进入微信收银台（UIPageFragmentActivity / WalletPayUI）
        if (isWechatCashierClass(nextClass)) {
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

        // 2. 经收银台验证后回到聊天主界面（微信发红包会先闪回 LuckyMoneyNewPrepareUI 再回 ChattingMainUI）
        if (draft != null &&
            draft.enteredCashierAtMs > 0L &&
            isWechatChatClass(nextClass) &&
            now - draft.enteredCashierAtMs >= MIN_CASHIER_STAY_MS &&
            now - draft.enteredCashierAtMs <= DRAFT_TTL_MS &&
            now - lastMatchedAtMs > 6_000L
        ) {
            pendingDraft = null
            // 仅弹出灵动岛让用户点「✓ 确认」，若用户中途取消点「✕」忽略即可，绝不误记账。
            val bill = ParsedPaymentBill(
                amountCents = draft.amountCents,
                type = "expense",
                merchant = draft.merchant,
                payChannel = "微信零钱",
                sourceApp = PaymentBillParser.SOURCE_WECHAT,
                sourceLabel = "微信",
                channel = PaymentBillParser.CHANNEL_ACCESSIBILITY,
                timestampMs = now,
                rawSummary = "[流程识别:${draft.kind}] ${shortClassName(prevClass)} -> ${shortClassName(nextClass)} · ¥${String.format(Locale.US, "%.2f", draft.amountCents / 100.0)}",
            )
            if (AutoCaptureRuntime.presentParsedBill(this, bill)) {
                lastMatchedAtMs = now
            }
        }
    }

    private fun scanActiveWindows(expectedPackage: String, activityClass: String) {
        try {
            val texts = collectVisibleNonPasswordTexts(expectedPackage)
            val now = System.currentTimeMillis()

            // A. 微信发红包 / 个人转账准备页：仅暂存金额与收款对象，不直接弹窗。
            if (expectedPackage == PaymentBillParser.PKG_WECHAT && isWechatPrepareClass(activityClass)) {
                updatePendingDraftFromPreparePage(activityClass, texts, now)
                return
            }

            val inPayPage = isPaymentActivityClass(activityClass)
            val hasCandidateKeyword = looksLikePaymentCandidate(texts)

            // 非支付专属页且不含支付结果关键词（如普通微信聊天页）：静默跳过，保护隐私且不刷日志。
            if (!inPayPage && !hasCandidateKeyword) {
                return
            }

            // B. 先尝试直接用无障碍节点文本解析。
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
                    // 处于支付专属页但节点未命中（例如 Kinda 自绘无障碍节点为空、或只露出按钮）
                    if (inPayPage) {
                        val shouldTryOcr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            !outcome.reason.startsWith("blocked_keyword:") &&
                            !ocrInFlight &&
                            now - lastOcrAtMs >= OCR_COOLDOWN_MS &&
                            now - lastMatchedAtMs >= 5_000L
                        if (shouldTryOcr) {
                            runInMemoryOcrFallback(expectedPackage, shortCls, texts)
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

    private fun updatePendingDraftFromPreparePage(
        activityClass: String,
        texts: List<String>,
        now: Long,
    ) {
        // 关键：发红包付完款后会短暂闪回 LuckyMoneyNewPrepareUI（约 100ms）再回到 ChattingMainUI。
        // 若当前草稿已经进入过收银台，在 3 秒内绝不覆盖清空 enteredCashierAtMs！
        val existing = pendingDraft
        if (existing != null &&
            existing.enteredCashierAtMs > 0L &&
            now - existing.enteredCashierAtMs < 20_000L
        ) {
            return
        }

        val cents = PaymentBillParser.extractDraftAmountCents(texts) ?: return
        val isRedPacket = activityClass.contains("LuckyMoney", ignoreCase = true)
        val kind = if (isRedPacket) "red_packet" else "transfer"
        val merchant = if (isRedPacket) {
            "微信红包"
        } else {
            val peer = PaymentBillParser.extractTransferPeer(texts)
            if (peer != null) "转账给 $peer" else "微信转账"
        }
        pendingDraft = PendingFlowDraft(
            kind = kind,
            amountCents = cents,
            merchant = merchant,
            createdAtMs = now,
        )
    }

    /**
     * 收集目标应用所有可见应用窗口中的非密码文本（修复收银台/结果页位于独立 Dialog Window 时漏抓的问题）。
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
            // 安全硬线：遇到密码输入控件仅跳过该节点及其子树，绝不读取内容，也不误杀同容器其它 Fragment。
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
     * Android 11+ 支付页无障碍文本缺失时的纯内存端上离线中文 OCR 兜底。
     * - 系统会对 FLAG_SECURE 密码页自动拒绝截图（返回错误码），天然防截密码；
     * - 截图仅驻留内存，识别完成立即 recycle，不落盘、不上传。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun runInMemoryOcrFallback(
        expectedPackage: String,
        classHint: String,
        a11yTexts: List<String>,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        ocrInFlight = true
        lastOcrAtMs = System.currentTimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBitmap = try {
                            Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace,
                            )
                        } catch (_: Exception) {
                            null
                        } finally {
                            try {
                                screenshot.hardwareBuffer.close()
                            } catch (_: Exception) {
                                // ignore
                            }
                        }
                        if (hwBitmap == null) {
                            ocrInFlight = false
                            return
                        }
                        val softBitmap = try {
                            hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (_: Exception) {
                            null
                        } finally {
                            hwBitmap.recycle()
                        }
                        if (softBitmap == null) {
                            ocrInFlight = false
                            return
                        }

                        val image = InputImage.fromBitmap(softBitmap, 0)
                        val recognizer = TextRecognition.getClient(
                            ChineseTextRecognizerOptions.Builder().build(),
                        )
                        recognizer.process(image)
                            .addOnSuccessListener { visionText ->
                                // 若异步 OCR 返回时界面已回到微信聊天页，不再拿聊天页内容参与解析，避免聊天文本进入诊断日志。
                                if (isWechatChatClass(currentClassName)) {
                                    return@addOnSuccessListener
                                }
                                val ocrLines = visionText.textBlocks.flatMap { block ->
                                    block.lines.map { it.text.trim() }
                                }.filter { it.isNotEmpty() }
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
                                    rawSummary = a11yTexts.take(12).joinToString(" | ").take(200),
                                )
                            }
                            .addOnCompleteListener {
                                softBitmap.recycle()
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
                        // FLAG_SECURE 密码页会被系统返回 ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (5)，安全记录原因。
                        AutoCaptureRuntime.recordDiagnosticInfo(
                            context = this@PaymentAccessibilityService,
                            packageName = expectedPackage,
                            status = "ignored",
                            reason = "ocr_denied_$errorCode:$classHint",
                            rawSummary = a11yTexts.take(12).joinToString(" | ").take(200),
                        )
                    }
                },
            )
        } catch (_: Exception) {
            ocrInFlight = false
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
            cls.endsWith(".RemittanceUI", ignoreCase = true)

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
    }

    override fun onDestroy() {
        isRunning = false
        pendingScan?.let { handler.removeCallbacks(it) }
        pendingScan = null
        pendingDraft = null
        super.onDestroy()
    }

    companion object {
        private const val DEBOUNCE_MS = 350L
        private const val MAX_TREE_DEPTH = 26
        private const val MAX_NODE_COUNT = 160
        private const val DRAFT_TTL_MS = 35_000L
        private const val MIN_CASHIER_STAY_MS = 1_200L
        private const val OCR_COOLDOWN_MS = 2_500L

        private val PAYMENT_CLASS_HINTS = listOf(
            "UIPageFragmentActivity",
            "Wallet",
            "Remittance",
            "PayUI",
            "PayResult",
            "Cashier",
            "Trade",
            "OrderInfo",
            "LuckyMoneyDetail",
            "MspContainerActivity",
            "FlyBirdWindowActivity",
            "AlipayCashier",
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
