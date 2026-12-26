package top.talyra42.verifin.capture

import java.util.Locale
import kotlin.math.roundToLong

/**
 * 解析出的一笔待确认支付账单（纯数据结构，不依赖 Android Framework，便于单测）。
 */
data class ParsedPaymentBill(
    val amountCents: Long,
    val type: String, // "expense" | "income"
    val merchant: String,
    val payChannel: String,
    val sourceApp: String, // "wechat" | "alipay"
    val sourceLabel: String,
    val channel: String, // "accessibility" | "notification" | "mock"
    val timestampMs: Long,
    val rawSummary: String,
) {
    val amount: Double get() = amountCents / 100.0

    fun fingerprint(): String = "$sourceApp|$type|$amountCents"

    fun sameChannelFingerprint(): String = "$sourceApp|$type|$amountCents|$merchant"
}

sealed class ParseOutcome {
    data class Matched(val bill: ParsedPaymentBill) : ParseOutcome()
    data class Ignored(val reason: String, val rawSummary: String) : ParseOutcome()
}

/**
 * 精细化双窗口去重器：
 * - 跨通道（无障碍 vs 通知栏）同应用+同方向+同金额在 45 秒内去重，防止同一笔支付弹两次；
 * - 同通道相同交易（含商户/类型）在 12 秒内去重，防止同一成功页重复扫描；
 * - 同通道不同商户/场景（例如 1 分钟内连续发 0.01 微信红包 + 转 0.01 给好友）互不拦截。
 */
class BillDeduplicator(
    private val crossChannelWindowMs: Long = 45_000L,
    private val sameChannelWindowMs: Long = 12_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class SeenEntry(
        val timestampMs: Long,
        val channel: String,
        val sameChannelKey: String,
    )

    private val recentByAmount = LinkedHashMap<String, MutableList<SeenEntry>>()

    @Synchronized
    fun isDuplicate(bill: ParsedPaymentBill): Boolean {
        val now = clockMs()
        prune(now)
        val amountKey = bill.fingerprint()
        val sameKey = bill.sameChannelFingerprint()
        val list = recentByAmount.getOrPut(amountKey) { mutableListOf() }

        for (seen in list) {
            val elapsed = now - seen.timestampMs
            if (seen.channel != bill.channel) {
                if (elapsed < crossChannelWindowMs) return true
            } else if (seen.sameChannelKey == sameKey && elapsed < sameChannelWindowMs) {
                return true
            }
        }
        list.add(SeenEntry(now, bill.channel, sameKey))
        return false
    }

    @Synchronized
    fun reset() {
        recentByAmount.clear()
    }

    private fun prune(now: Long) {
        val maxWindow = maxOf(crossChannelWindowMs, sameChannelWindowMs)
        val iter = recentByAmount.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.removeAll { now - it.timestampMs >= maxWindow }
            if (entry.value.isEmpty()) {
                iter.remove()
            }
        }
    }
}

/**
 * 纯本地确定性支付账单解析器（主力支持微信 + 支付宝）。
 *
 * 设计原则：
 * 1. 高精度、低误报：宁可忽略非支付页，也不在聊天页/密码页/历史账单详情页乱弹弹窗。
 * 2. 兼容微信/支付宝新版与旧版支付成功页节点文本及通知栏文案。
 */
object PaymentBillParser {
    const val PKG_WECHAT = "com.tencent.mm"
    const val PKG_ALIPAY = "com.eg.android.AlipayGphone"

    const val SOURCE_WECHAT = "wechat"
    const val SOURCE_ALIPAY = "alipay"

    const val CHANNEL_ACCESSIBILITY = "accessibility"
    const val CHANNEL_NOTIFICATION = "notification"
    const val CHANNEL_MOCK = "mock"

    private const val MAX_VALID_AMOUNT_CENTS = 100_000_000L // 100 万元上限，防误抓订单号

    // 明确的阻断词：密码页、待支付确认页、付款码页、历史账单详情页（用户翻看旧账单时不应再弹窗）。
    private val accessibilityBlockKeywords = listOf(
        "输入支付密码",
        "请输入支付密码",
        "忘记密码",
        "指纹支付",
        "面容支付",
        "验证指纹",
        "确认支付",
        "确认付款",
        "立即支付",
        "立即付款",
        "塞钱进红包",
        "向商家付款",
        "付款码",
        "二维码收款",
        "支付失败",
        "付款失败",
        "余额不足",
        "密码错误",
        "账单详情",
        "交易单号",
        "商户单号",
        "商家订单号",
        "对此订单有疑惑",
        "对此订单有疑问",
        "联系商户",
        "申请开发票",
        "红包封面",
        "聊天设置",
        "资金往来记录",
        "给对方回个话",
    )

    // 支付成功页强锚点词（页面节点必须至少命中一个）。
    private val accessibilitySuccessKeywords = listOf(
        "支付成功",
        "付款成功",
        "交易成功",
        "转账成功",
        "支付完成",
        "付款完成",
        "已支付",
        "已付款",
        "已收款",
        "收款成功",
        "已存入零钱",
        "已存入余额",
        "扣款成功",
        "确认收款",
        "待对方收款",
        "等待对方收款",
        "待对方确认",
        "已发起转账",
        "已转账",
    )

    // 通知栏强干扰/营销屏蔽词。
    private val notificationNoiseKeywords = listOf(
        "验证码",
        "登录提醒",
        "蚂蚁森林",
        "蚂蚁庄园",
        "芭芭拉农场",
        "集五福",
        "抽奖",
        "立减金",
        "优惠券",
        "代金券",
        "红包封面",
        "待支付",
        "未支付",
        "支付失败",
        "付款失败",
        "即将到期",
        "还款提醒",
        "账单已出",
        "语音通话",
        "视频通话",
    )

    // 通知栏有效交易关键词。
    private val notificationTradeKeywords = listOf(
        "支付成功",
        "付款成功",
        "消费",
        "支出",
        "扣款",
        "扣费",
        "已支付",
        "已付款",
        "收款",
        "到账",
        "入账",
        "转入",
        "转账",
        "微信支付凭证",
        "支付凭证",
        "动账通知",
        "交易提醒",
        "成功付款",
        "已收钱",
    )

    private val incomeKeywords = listOf(
        "已收款",
        "收款成功",
        "收款到账",
        "收到转账",
        "收钱码收款",
        "商家收款",
        "收款",
        "已收钱",
        "钱已入袋",
        "已存入零钱",
        "已存入余额",
        "到账",
        "入账",
        "退款到账",
        "退回",
        "转账给你",
        "转给你",
        "向你转账",
        "给你转账",
        "向你付款",
        "发给你",
    )

    // 强收入信号：一旦出现（哪怕同页带“转账”字样），必为收入而非支出。
    private val strongIncomeKeywords = listOf(
        "转账给你",
        "转给你",
        "向你转账",
        "给你转账",
        "向你付款",
        "收到转账",
        "收款成功",
        "已收款",
        "已收钱",
        "钱已入袋",
        "已存入零钱",
        "已存入余额",
        "收款到账",
        "退款到账",
    )

    private val expenseOverrideKeywords = listOf(
        "支付成功",
        "付款成功",
        "交易成功",
        "转账成功",
        "支付完成",
        "付款完成",
        "扣款成功",
        "确认收款",
        "待对方收款",
        "等待对方收款",
        "已发起转账",
        "已转账",
        "向商家付款",
        "付款给",
        "消费",
        "支出",
        "已支付",
        "已付款",
        "扣费",
        "自动扣款",
    )

    // 带货币符号金额（优先级最高）：¥28.50、￥ 1,234.56
    private val currencySymbolAmountRegex =
        Regex("""[¥￥]\s*([0-9]{1,7}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)""")

    // 带“元”单位金额：28.50元、消费12.5元
    private val yuanAmountRegex =
        Regex("""(?<![0-9])([0-9]{1,7}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元""")

    // 独立纯数字金额节点（仅在支付成功页节点列表中，如 "28.50" 与前面单独的 "¥" 节点相邻）。
    private val standaloneDecimalRegex =
        Regex("""^([0-9]{1,7}(?:,[0-9]{3})*\.[0-9]{2})$""")

    // 商户标签前缀（页面或通知中常见）。
    private val merchantFieldLabels = listOf(
        "收款方",
        "商户全称",
        "商户名称",
        "商家名称",
        "商品说明",
        "付款给",
        "收款人",
        "对方账户",
        "商户",
        "商家",
    )

    // 支付方式标签前缀。
    private val payChannelFieldLabels = listOf(
        "支付方式",
        "付款方式",
        "扣款方式",
        "扣款账户",
    )

    // 非商户文本的黑名单（用于从支付成功页启发式挑选商户名时剔除 UI 按钮/标签）。
    private val nonMerchantTokens = setOf(
        "支付成功",
        "付款成功",
        "转账成功",
        "收款成功",
        "已收款",
        "扣款成功",
        "完成",
        "关闭",
        "返回",
        "微信支付",
        "支付宝",
        "收款方",
        "支付方式",
        "付款方式",
        "付款金额",
        "优惠",
        "立减",
        "查看账单",
        "账单详情",
        "商家服务",
        "更多服务",
        "记一笔",
        "摇优惠",
        "零钱",
        "零钱通",
        "花呗",
        "余额宝",
        "账户余额",
        "余额",
        "￥",
        "¥",
    )

    private val bankNameRegex = Regex(
        """((?:招商|工商|建设|农业|中国|交通|邮储|邮政储蓄|中信|平安|兴业|民生|光大|浦发|广发|华夏|北京|上海|宁波|杭州|南京|江苏|微众|网商)银行(?:\s*[\(（]?\d{4}[\)）]?)?)"""
    )

    private val knownPayChannels = listOf(
        "零钱通",
        "微信支付分",
        "亲属卡",
        "亲情卡",
        "零钱",
        "花呗分期",
        "花呗",
        "余额宝",
        "账户余额",
        "余额",
        "信用卡",
        "储蓄卡",
    )

    fun sourceAppForPackage(packageName: String): String? = when (packageName) {
        PKG_WECHAT -> SOURCE_WECHAT
        PKG_ALIPAY -> SOURCE_ALIPAY
        else -> null
    }

    fun sourceLabel(sourceApp: String): String = when (sourceApp) {
        SOURCE_WECHAT -> "微信"
        SOURCE_ALIPAY -> "支付宝"
        else -> sourceApp
    }

    /**
     * 解析无障碍页面采集到的可见文本节点列表。
     */
    fun parseAccessibilityNodes(
        packageName: String,
        rawNodes: List<String>,
        timestampMs: Long = System.currentTimeMillis(),
    ): ParseOutcome {
        val sourceApp = sourceAppForPackage(packageName)
            ?: return ParseOutcome.Ignored("unsupported_package", packageName)

        val nodes = rawNodes
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() }
            .distinct()

        val summary = buildSummary(nodes)
        if (nodes.isEmpty()) {
            return ParseOutcome.Ignored("empty_nodes", summary)
        }

        val joined = nodes.joinToString("\n")

        // 1. 强阻断检查（密码页、付款前确认页、历史账单详情页）
        for (block in accessibilityBlockKeywords) {
            if (joined.contains(block)) {
                return ParseOutcome.Ignored("blocked_keyword:$block", summary)
            }
        }

        // 2. 必须包含支付成功特征词
        val matchedAnchor = accessibilitySuccessKeywords.firstOrNull { joined.contains(it) }
            ?: return ParseOutcome.Ignored("no_success_keyword", summary)

        // 3. 提取金额
        val amountCents = extractAmountFromNodes(nodes, joined)
            ?: return ParseOutcome.Ignored("no_amount", summary)

        // 4. 判断收支方向
        val type = detectEntryType(joined, matchedAnchor)

        // 5. 提取支付方式与商户名
        val payChannel = extractPayChannel(nodes, joined, sourceApp)
        val merchant = extractMerchantFromNodes(nodes, payChannel, sourceApp)

        return ParseOutcome.Matched(
            ParsedPaymentBill(
                amountCents = amountCents,
                type = type,
                merchant = merchant,
                payChannel = payChannel,
                sourceApp = sourceApp,
                sourceLabel = sourceLabel(sourceApp),
                channel = CHANNEL_ACCESSIBILITY,
                timestampMs = timestampMs,
                rawSummary = summary,
            ),
        )
    }

    /**
     * 解析通知栏捕获到的文本（title + content）。
     */
    fun parseNotification(
        packageName: String,
        title: String,
        content: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): ParseOutcome {
        val sourceApp = sourceAppForPackage(packageName)
            ?: return ParseOutcome.Ignored("unsupported_package", packageName)

        val cleanTitle = normalizeText(title)
        val cleanContent = normalizeText(content)
        val combined = listOf(cleanTitle, cleanContent).filter { it.isNotEmpty() }.joinToString(" | ")
        val summary = combined.take(180)

        if (combined.isEmpty()) {
            return ParseOutcome.Ignored("empty_notification", summary)
        }

        // 1. 屏蔽营销/验证码/聊天类噪音
        for (noise in notificationNoiseKeywords) {
            if (combined.contains(noise)) {
                return ParseOutcome.Ignored("noise_keyword:$noise", summary)
            }
        }

        // 微信普通好友聊天通知（非微信支付/服务通知/收款助手）：避免好友发“转你100元”误触发
        if (sourceApp == SOURCE_WECHAT) {
            val trustedWechatHeader = cleanTitle.contains("微信支付") ||
                cleanTitle.contains("微信收款") ||
                cleanTitle.contains("收款助手") ||
                cleanTitle.contains("服务通知") ||
                cleanTitle.contains("支付凭证") ||
                cleanContent.contains("微信支付凭证") ||
                cleanContent.contains("微信支付收款") ||
                cleanContent.contains("微信支付付款")
            if (!trustedWechatHeader) {
                return ParseOutcome.Ignored("wechat_non_payment_notification", summary)
            }
        }

        // 2. 必须包含交易动词/凭证词
        val matchedTrade = notificationTradeKeywords.firstOrNull { combined.contains(it) }
            ?: return ParseOutcome.Ignored("no_trade_keyword", summary)

        // 3. 提取金额
        val amountCents = extractAmountFromText(combined)
            ?: return ParseOutcome.Ignored("no_amount", summary)

        // 4. 方向
        val type = detectEntryType(combined, matchedTrade)

        // 5. 渠道与商户
        val lines = listOf(cleanTitle, cleanContent).flatMap { it.split('\n', '，', ',', '；', ';') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val payChannel = extractPayChannel(lines, combined, sourceApp)
        val merchant = extractMerchantFromNotification(cleanTitle, cleanContent, sourceApp)

        return ParseOutcome.Matched(
            ParsedPaymentBill(
                amountCents = amountCents,
                type = type,
                merchant = merchant,
                payChannel = payChannel,
                sourceApp = sourceApp,
                sourceLabel = sourceLabel(sourceApp),
                channel = CHANNEL_NOTIFICATION,
                timestampMs = timestampMs,
                rawSummary = summary,
            ),
        )
    }

    private fun extractAmountFromNodes(nodes: List<String>, joined: String): Long? {
        // 优先 1：同行带货币符号（¥28.50 / ￥28.50）
        for (node in nodes) {
            val match = currencySymbolAmountRegex.find(node)
            if (match != null) {
                val cents = parseAmountToCents(match.groupValues[1])
                if (cents != null) return cents
            }
        }
        // 优先 2：拆成两个相邻节点的情况（例如微信支付成功页常把 "¥" 和 "28.50" 拆成两个 TextView）
        for (i in nodes.indices) {
            if (nodes[i] == "¥" || nodes[i] == "￥") {
                val next = nodes.getOrNull(i + 1) ?: continue
                val cents = parseAmountToCents(next)
                if (cents != null) return cents
            }
        }
        // 优先 3：带“元”字
        val yuan = yuanAmountRegex.find(joined)
        if (yuan != null) {
            val cents = parseAmountToCents(yuan.groupValues[1])
            if (cents != null) return cents
        }
        // 优先 4：独立两位小数节点（跳过带优惠/立减的邻近行）
        for (i in nodes.indices) {
            val node = nodes[i]
            val match = standaloneDecimalRegex.matchEntire(node) ?: continue
            val prev = nodes.getOrNull(i - 1) ?: ""
            if (prev.contains("优惠") || prev.contains("立减") || prev.contains("折扣")) {
                continue
            }
            val cents = parseAmountToCents(match.groupValues[1])
            if (cents != null) return cents
        }
        return null
    }

    private fun extractAmountFromText(text: String): Long? {
        currencySymbolAmountRegex.find(text)?.let { m ->
            parseAmountToCents(m.groupValues[1])?.let { return it }
        }
        yuanAmountRegex.find(text)?.let { m ->
            parseAmountToCents(m.groupValues[1])?.let { return it }
        }
        // 兼容“消费 28.50”、“收款28.50”等紧跟交易动词的金额
        val verbAmount = Regex("""(?:消费|支付|付款|支出|扣款|扣费|收款|到账|入账|转入)\s*[:：]?\s*([0-9]{1,7}(?:,[0-9]{3})*\.[0-9]{1,2})""")
            .find(text)
        if (verbAmount != null) {
            parseAmountToCents(verbAmount.groupValues[1])?.let { return it }
        }
        return null
    }

    private fun parseAmountToCents(raw: String): Long? {
        val cleaned = raw.replace(",", "").trim()
        val value = cleaned.toDoubleOrNull() ?: return null
        if (value <= 0.0) return null
        val cents = (value * 100.0).roundToLong()
        if (cents <= 0L || cents > MAX_VALID_AMOUNT_CENTS) return null
        return cents
    }

    private fun detectEntryType(text: String, anchor: String): String {
        // 明确以支出成功词为锚点时需先剔除“收款方/收款人”标签字样，防止误判为收入；
        // 但若命中强收入信号（如“转账给你”“收款成功”“钱已入袋”“已存入零钱/余额”），必为收入。
        val sanitized = text
            .replace("收款方", "")
            .replace("收款人", "")
            .replace("收款商家", "")
            .replace("二维码收款", "")
        if (strongIncomeKeywords.any { sanitized.contains(it) }) {
            return "income"
        }
        if (expenseOverrideKeywords.any { anchor.contains(it) || sanitized.contains(it) }) {
            return "expense"
        }
        if (incomeKeywords.any { sanitized.contains(it) }) {
            return "income"
        }
        return "expense"
    }

    private fun extractPayChannel(nodes: List<String>, joined: String, sourceApp: String): String {
        // 1. 优先看带“支付方式/付款方式”标签的同节点或下一节点
        for (i in nodes.indices) {
            val node = nodes[i]
            for (label in payChannelFieldLabels) {
                if (node == label || node == "$label:" || node == "$label：") {
                    val next = nodes.getOrNull(i + 1)
                    if (!next.isNullOrBlank() && next.length <= 24) {
                        return next
                    }
                }
                val prefixColon = Regex("^$label\\s*[:：]\\s*(.+)$").find(node)
                if (prefixColon != null) {
                    val value = prefixColon.groupValues[1].trim()
                    if (value.isNotEmpty() && value.length <= 24) return value
                }
            }
        }
        // 2. 银行卡名
        bankNameRegex.find(joined)?.let { return it.groupValues[1].trim() }
        // 3. 已知渠道名
        for (channel in knownPayChannels) {
            if (joined.contains(channel)) {
                return channel
            }
        }
        return if (sourceApp == SOURCE_WECHAT) "微信零钱" else "支付宝"
    }

    private fun extractMerchantFromNodes(
        nodes: List<String>,
        payChannel: String,
        sourceApp: String,
    ): String {
        val joined = nodes.joinToString("\n")
        // 0. 优先识别“别人转给我”的收入文案：“张三转账给你” / “张三向你转账”
        val incomingPatterns = listOf(
            Regex("""([^\n|]{1,20}?)\s*(?:转账给你|向你转账|给你转账|向你付款)"""),
            Regex("""来自\s*([^\n|]{1,20}?)\s*(?:的)?(?:转账|收款|红包)"""),
        )
        for (regex in incomingPatterns) {
            val sender = regex.find(joined)?.groupValues?.getOrNull(1)?.trim()
            if (!sender.isNullOrBlank() && sender.length <= 20 && isLikelyMerchant(sender, payChannel)) {
                return "来自 $sender"
            }
        }

        // 1. 显式标签配对（如 ["收款方", "瑞幸咖啡"] 或 ["收款方", "宝(杨静宇)"]）
        for (i in nodes.indices) {
            val node = nodes[i]
            for (label in merchantFieldLabels) {
                if (node == label || node == "$label:" || node == "$label：") {
                    val next = nodes.getOrNull(i + 1)
                    if (!next.isNullOrBlank() && isLikelyMerchant(next, payChannel)) {
                        return cleanMerchant(next)
                    }
                }
                val inline = Regex("^$label\\s*[:：]\\s*(.+)$").find(node)
                if (inline != null) {
                    val value = inline.groupValues[1].trim()
                    if (isLikelyMerchant(value, payChannel)) return cleanMerchant(value)
                }
            }
        }

        // 2. 转账专属文案：“待张三确认收款” / “等待张三收款” / “转账给张三”（排除“你/您/我”）
        val transferPatterns = listOf(
            Regex("""待\s*([^\n]{1,20}?)\s*确认收款"""),
            Regex("""等待\s*([^\n]{1,20}?)\s*收款"""),
            Regex("""转账给\s*([^\n]{1,20})"""),
            Regex("""付款给\s*([^\n]{1,20})"""),
        )
        for (regex in transferPatterns) {
            val peer = regex.find(joined)?.groupValues?.getOrNull(1)?.trim()
            if (!peer.isNullOrBlank() &&
                peer !in setOf("对方", "你", "您", "我", "好友") &&
                peer.length <= 20
            ) {
                return "转账给 $peer"
            }
        }
        if (joined.contains("确认收款") || joined.contains("已转账") || joined.contains("转账成功")) {
            return if (sourceApp == SOURCE_WECHAT) "微信转账" else "支付宝转账"
        }

        // 2. 启发式：微信/支付宝支付成功页里，商户名通常紧挨着金额上方或“支付成功”下方
        val amountIdx = nodes.indexOfFirst {
            currencySymbolAmountRegex.containsMatchIn(it) || standaloneDecimalRegex.matches(it)
        }
        if (amountIdx >= 0) {
            // 优先查金额前面 1~3 个节点（微信支付成功页结构：支付成功 -> 商户名 -> ¥ -> 18.50）
            for (offset in 1..3) {
                val cand = nodes.getOrNull(amountIdx - offset) ?: continue
                if (isLikelyMerchant(cand, payChannel)) {
                    return cleanMerchant(cand)
                }
            }
            // 再查金额后面 1~3 个节点
            for (offset in 1..3) {
                val cand = nodes.getOrNull(amountIdx + offset) ?: continue
                if (isLikelyMerchant(cand, payChannel)) {
                    return cleanMerchant(cand)
                }
            }
        }

        return if (sourceApp == SOURCE_WECHAT) "微信支付" else "支付宝支付"
    }

    private fun extractMerchantFromNotification(
        title: String,
        content: String,
        sourceApp: String,
    ): String {
        val combined = "$title\n$content"
        // 优先识别“别人转给我”
        val incomingPatterns = listOf(
            Regex("""([^\n，,。；;¥￥0-9]{1,20}?)\s*(?:向你转账|给你转账|转账给你|向你付款)"""),
            Regex("""来自\s*([^\n，,。；;¥￥]{2,22}?)\s*(?:的)?(?:收款|转账|退款)"""),
        )
        for (regex in incomingPatterns) {
            val found = regex.find(combined)?.groupValues?.getOrNull(1)?.trim()
            if (!found.isNullOrBlank() && isLikelyMerchant(found, "")) {
                return "来自 ${cleanMerchant(found)}"
            }
        }
        // 常见模式：“向瑞幸咖啡付款18.50元”、“在美团外卖消费32.00元”、“收款方：xxx”
        val patterns = listOf(
            Regex("""(?:收款方|商户|商家|付款给|对方)\s*[:：]?\s*([^\n，,。；;¥￥0-9]{2,24})"""),
            Regex("""(?:向|在)\s*([^\n，,。；;¥￥]{2,22}?)\s*(?:付款|支付|消费|转账)"""),
        )
        for (regex in patterns) {
            val found = regex.find(combined)?.groupValues?.getOrNull(1)?.trim()
            if (!found.isNullOrBlank() && isLikelyMerchant(found, "")) {
                return cleanMerchant(found)
            }
        }
        return if (sourceApp == SOURCE_WECHAT) "微信支付" else "支付宝支付"
    }

    private fun isLikelyMerchant(text: String, payChannel: String): Boolean {
        val t = text.trim()
        if (t.length < 2 || t.length > 32) return false
        if (t in nonMerchantTokens) return false
        if (payChannel.isNotEmpty() && (t == payChannel || t.contains(payChannel))) return false
        if (currencySymbolAmountRegex.containsMatchIn(t)) return false
        if (standaloneDecimalRegex.matches(t)) return false
        if (t.all { it.isDigit() || it == '.' || it == '-' || it == ':' || it == '/' || it == ' ' }) return false
        val bannedSubstrings = listOf(
            "优惠",
            "立减",
            "积分",
            "支付成功",
            "付款成功",
            "转账成功",
            "已完成",
            "查看更多",
            "点击查看",
            "服务通知",
            "支付方式",
            "付款方式",
            "银行",
        )
        if (bannedSubstrings.any { t.contains(it) }) return false
        return true
    }

    private fun cleanMerchant(raw: String): String =
        raw.trim().removePrefix("给").removePrefix("向").trim().take(28)

    private fun normalizeText(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace(Regex("[ \\t]+"), " ")
            .trim()

    private fun buildSummary(nodes: List<String>): String =
        nodes.take(18).joinToString(" | ").take(220)

    /**
     * 从发红包页 / 转账准备页提取当前填写的金额（仅用于状态机暂存，不直接触发记账）。
     * 兼容带货币符号（¥0.01）、OCR 误识货币符（Y/M/羊/半/₹/V）、独立小数（0.01）以及纯整数金额输入。
     */
    fun extractDraftAmountCents(rawNodes: List<String>): Long? {
        val nodes = rawNodes.map { normalizeText(it) }.filter { it.isNotEmpty() }
        if (nodes.isEmpty()) return null
        val joined = nodes.joinToString("\n")
        extractAmountFromNodes(nodes, joined)?.let { return it }

        // 发红包/转账页大字金额 OCR 常把粗体 "¥" 误识成 Y/M/V/羊/半/₹/夫
        val ocrSymbolAmountRegex =
            Regex("""[¥￥YMV羊半₹夫]\s*([0-9]{1,5}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)""")
        for (node in nodes) {
            val m = ocrSymbolAmountRegex.find(node) ?: continue
            val cents = parseAmountToCents(m.groupValues[1]) ?: continue
            if (cents > 0L) return cents
        }

        // 优先纯小数（如 "0.01" / "12.5"）
        val plainDecimalRegex = Regex("""^([0-9]{1,5}\.[0-9]{1,2})$""")
        for (node in nodes) {
            val m = plainDecimalRegex.matchEntire(node) ?: continue
            val cents = parseAmountToCents(m.groupValues[1]) ?: continue
            if (cents > 0L) return cents
        }

        // 兜底纯整数（如发 5 元 / 50 元 / 200 元红包；排除个数及明显非金额数字）
        val plainIntRegex = Regex("""^([1-9][0-9]{0,4})$""")
        for (i in nodes.indices) {
            val node = nodes[i]
            val m = plainIntRegex.matchEntire(node) ?: continue
            val prev = nodes.getOrNull(i - 1) ?: ""
            val next = nodes.getOrNull(i + 1) ?: ""
            if (prev.contains("个数") || next.contains("个") || prev.contains("微信号")) continue
            val cents = parseAmountToCents(m.groupValues[1]) ?: continue
            if (cents > 0L) return cents
        }
        return null
    }

    /**
     * 从转账输入页提取收款对象名称（例如“转账给张三(**宇)” -> “张三”）。
     */
    fun extractTransferPeer(rawNodes: List<String>): String? {
        val cleanedNodes = rawNodes.map { normalizeText(it) }.filter { it.isNotEmpty() }
        val joined = cleanedNodes.joinToString("\n")
        val patterns = listOf(
            Regex("""(?:转账给|付款给|向)\s*([^\n(（]{1,24})"""),
            Regex("""收款人\s*[:：]?\s*([^\n(（]{1,24})"""),
        )
        for (regex in patterns) {
            val peer = regex.find(joined)?.groupValues?.getOrNull(1)?.trim()
            if (!peer.isNullOrBlank() &&
                peer != "好友" &&
                peer != "对方" &&
                !peer.contains("转账") &&
                !peer.contains("金额")
            ) {
                return peer.take(20)
            }
        }
        return null
    }

    fun formatSignedAmount(type: String, amountCents: Long): String {
        val prefix = if (type == "income") "+¥" else "-¥"
        val yuan = amountCents / 100.0
        return prefix + String.format(Locale.US, "%.2f", yuan)
    }
}
