package top.talyra42.verifin.capture

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 微信 / 支付宝支付成功页节点采集服务（仅 github flavor 声明）。
 *
 * 安全与低耗电约束：
 * 1. Manifest 配置仅监听 com.tencent.mm 与 com.eg.android.AlipayGphone；
 * 2. 遇到密码输入框（isPassword == true）立即中止整页扫描；
 * 3. 350ms 防抖等待支付结果页渲染稳定；
 * 4. 不含支付/金额特征词的普通页面（如聊天页）直接静默丢弃，不写入诊断日志。
 */
class PaymentAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var pendingScan: Runnable? = null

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
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        // 350ms 防抖：等支付成功页动画和金额数字渲染完整再采集。
        pendingScan?.let { handler.removeCallbacks(it) }
        val task = Runnable { scanActiveWindow(pkg) }
        pendingScan = task
        handler.postDelayed(task, DEBOUNCE_MS)
    }

    private fun scanActiveWindow(expectedPackage: String) {
        try {
            val root = rootInActiveWindow ?: return
            val rootPkg = root.packageName?.toString()
            if (rootPkg != null && rootPkg != expectedPackage) {
                return
            }

            val texts = ArrayList<String>(48)
            var hitPasswordField = false

            fun collect(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > MAX_TREE_DEPTH || texts.size >= MAX_NODE_COUNT || hitPasswordField) {
                    return
                }
                if (node.isPassword) {
                    hitPasswordField = true
                    return
                }
                if (!node.isVisibleToUser) {
                    return
                }
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 120 }
                    ?.let { texts.add(it) }
                node.contentDescription?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() && it.length <= 120 && it != node.text?.toString()?.trim() }
                    ?.let { texts.add(it) }

                val count = node.childCount
                for (i in 0 until count) {
                    if (hitPasswordField || texts.size >= MAX_NODE_COUNT) break
                    collect(node.getChild(i), depth + 1)
                }
            }

            collect(root, 0)
            if (hitPasswordField || texts.isEmpty()) {
                return
            }

            // 预过滤：普通聊天页/首页不含支付结果特征词，直接静默跳过，既省电又保护隐私。
            if (!looksLikePaymentCandidate(texts)) {
                return
            }

            AutoCaptureRuntime.onAccessibilityCaptured(this, expectedPackage, texts)
        } catch (_: Exception) {
            // 系统切换窗口瞬间 rootInActiveWindow 可能失效，安全忽略即可。
        }
    }

    private fun looksLikePaymentCandidate(texts: List<String>): Boolean {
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
        super.onDestroy()
    }

    companion object {
        private const val DEBOUNCE_MS = 350L
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_NODE_COUNT = 140

        private val CANDIDATE_KEYWORDS = listOf(
            "支付成功",
            "付款成功",
            "转账成功",
            "收款成功",
            "已收款",
            "扣款成功",
            "已存入零钱",
            "微信支付凭证",
        )

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
