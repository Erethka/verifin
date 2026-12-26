package top.talyra42.verifin.capture

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import top.talyra42.verifin.LedgerRuntime
import top.talyra42.verifin.MainActivity

/**
 * 自动识账与灵动岛悬浮窗运行时，挂载在单例 [LedgerRuntime] 上（channel: `verifin/auto_capture`）。
 *
 * 与 [top.talyra42.verifin.MuseSyncRuntime] 采用相同的单引擎架构：
 * 即使 VeriFin 处于后台，点击灵动岛「✓ 确认」也会唤醒共享的 FlutterEngine 直接经
 * VeriFinController 写账，避免双引擎同时操作 SQLite。
 */
object AutoCaptureRuntime {
    private const val CHANNEL_NAME = "verifin/auto_capture"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val deduplicator = BillDeduplicator()

    private var channel: MethodChannel? = null
    private var dartReady: Boolean = false
    private var mockSequence: Int = 0

    // 若用户在冷启动引擎尚未 ready 时点击确认或详情编辑，先暂存队列，待 ready 立即派发。
    private val pendingCommits = ArrayDeque<Map<String, Any?>>()
    private var pendingEditDraft: Map<String, Any?>? = null

    fun attach(context: Context, engine: FlutterEngine) {
        val app = context.applicationContext
        val methodChannel = MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL_NAME)
        channel = methodChannel
        methodChannel.setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "ready" -> {
                        dartReady = true
                        result.success(isFlavorSupported(app))
                        flushPendingToDart()
                    }
                    "isSupported" -> result.success(isFlavorSupported(app))
                    "getConfig" -> {
                        val cfg = CapturePrefs.readConfig(app)
                        result.success(
                            mapOf(
                                "enabled" to cfg.enabled,
                                "wechatEnabled" to cfg.wechatEnabled,
                                "alipayEnabled" to cfg.alipayEnabled,
                                "islandDurationSec" to cfg.islandDurationSec,
                            ),
                        )
                    }
                    "updateConfig" -> {
                        val current = CapturePrefs.readConfig(app)
                        val updated = AutoCaptureConfig(
                            enabled = call.argument<Boolean>("enabled") ?: current.enabled,
                            wechatEnabled = call.argument<Boolean>("wechatEnabled") ?: current.wechatEnabled,
                            alipayEnabled = call.argument<Boolean>("alipayEnabled") ?: current.alipayEnabled,
                            islandDurationSec = call.argument<Int>("islandDurationSec") ?: current.islandDurationSec,
                        )
                        CapturePrefs.writeConfig(app, updated)
                        result.success(true)
                    }
                    "syncCatalog" -> {
                        @Suppress("UNCHECKED_CAST")
                        val rawCats = call.argument<List<Map<String, Any?>>>("categories").orEmpty()
                        @Suppress("UNCHECKED_CAST")
                        val rawAccs = call.argument<List<Map<String, Any?>>>("accounts").orEmpty()
                        val defaultAccountId = call.argument<String>("defaultAccountId")
                        val cats = rawCats.mapNotNull { m ->
                            val id = m["id"] as? String ?: return@mapNotNull null
                            val name = m["name"] as? String ?: return@mapNotNull null
                            val type = m["type"] as? String ?: "expense"
                            CatalogItem(id = id, name = name, type = type)
                        }
                        val accs = rawAccs.mapNotNull { m ->
                            val id = m["id"] as? String ?: return@mapNotNull null
                            val name = m["name"] as? String ?: return@mapNotNull null
                            CatalogItem(id = id, name = name)
                        }
                        CapturePrefs.saveCatalog(app, cats, accs, defaultAccountId)
                        result.success(true)
                    }
                    "getPermissionStatus" -> result.success(readPermissionStatus(app))
                    "openAccessibilitySettings" -> {
                        openSettingsIntent(app, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        result.success(true)
                    }
                    "openNotificationListenerSettings" -> {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        } else {
                            Intent(Settings.ACTION_SETTINGS)
                        }
                        openSettingsIntent(app, intent)
                        result.success(true)
                    }
                    "openOverlaySettings" -> {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${app.packageName}"),
                            )
                        } else {
                            Intent(Settings.ACTION_SETTINGS)
                        }
                        openSettingsIntent(app, intent)
                        result.success(true)
                    }
                    "openBatteryOptimizationSettings" -> {
                        openBatterySettings(app)
                        result.success(true)
                    }
                    "openAppDetailsSettings" -> {
                        openSettingsIntent(
                            app,
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${app.packageName}"),
                            ),
                        )
                        result.success(true)
                    }
                    "rebindNotificationListener" -> {
                        result.success(PaymentNotificationListenerService.requestRebindSafe(app))
                    }
                    "getDiagnostics" -> {
                        val list = CaptureDiagnosticsStore.readAll(app).map { it.toMap() }
                        result.success(list)
                    }
                    "clearDiagnostics" -> {
                        CaptureDiagnosticsStore.clear(app)
                        deduplicator.reset()
                        result.success(true)
                    }
                    "consumePendingEditDraft" -> {
                        val draft = pendingEditDraft
                        pendingEditDraft = null
                        result.success(draft)
                    }
                    "triggerMockBill" -> {
                        val ok = triggerMockPopup(app)
                        result.success(ok)
                    }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("AUTO_CAPTURE_ERROR", e.message ?: "Auto capture call failed", null)
            }
        }
    }

    /**
     * 检查当前 APK（flavor）是否在 Manifest 中声明了自动识账服务。
     * Play flavor 未声明这些服务，因此返回 false，彻底与 Play 政策隔离。
     */
    fun isFlavorSupported(context: Context): Boolean {
        return try {
            val component = ComponentName(context, PaymentAccessibilityService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getServiceInfo(
                    component,
                    PackageManager.ComponentInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getServiceInfo(component, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun onAccessibilityCaptured(context: Context, packageName: String, nodes: List<String>) {
        if (!isFlavorSupported(context)) return
        val outcome = PaymentBillParser.parseAccessibilityNodes(packageName, nodes)
        handleOutcome(context, packageName, PaymentBillParser.CHANNEL_ACCESSIBILITY, outcome)
    }

    fun handleAccessibilityOutcome(
        context: Context,
        packageName: String,
        outcome: ParseOutcome,
        logIgnored: Boolean = true,
        classHint: String = "",
    ) {
        if (!isFlavorSupported(context)) return
        val decorated = when (outcome) {
            is ParseOutcome.Matched -> outcome
            is ParseOutcome.Ignored -> {
                if (!logIgnored) return
                val reason = if (classHint.isNotBlank()) "${outcome.reason} ($classHint)" else outcome.reason
                ParseOutcome.Ignored(reason, outcome.rawSummary)
            }
        }
        handleOutcome(context, packageName, PaymentBillParser.CHANNEL_ACCESSIBILITY, decorated)
    }

    fun recordDiagnosticInfo(
        context: Context,
        packageName: String,
        status: String,
        reason: String,
        rawSummary: String,
    ) {
        val app = context.applicationContext
        val sourceApp = PaymentBillParser.sourceAppForPackage(packageName) ?: packageName
        CaptureDiagnosticsStore.record(
            app,
            CaptureDiagnosticRecord(
                timestampMs = System.currentTimeMillis(),
                sourceApp = sourceApp,
                channel = PaymentBillParser.CHANNEL_ACCESSIBILITY,
                status = status,
                reason = reason,
                rawSummary = rawSummary,
            ),
        )
    }

    fun presentParsedBill(context: Context, bill: ParsedPaymentBill): Boolean {
        if (!isFlavorSupported(context)) return false
        val app = context.applicationContext
        if (deduplicator.isDuplicate(bill)) {
            CaptureDiagnosticsStore.record(
                app,
                CaptureDiagnosticRecord(
                    timestampMs = bill.timestampMs,
                    sourceApp = bill.sourceApp,
                    channel = bill.channel,
                    status = "deduped",
                    reason = "dedup_60s",
                    rawSummary = bill.rawSummary,
                    amount = bill.amount,
                    merchant = bill.merchant,
                    type = bill.type,
                    payChannel = bill.payChannel,
                ),
            )
            return false
        }
        return presentBillIsland(app, bill)
    }

    fun onNotificationCaptured(context: Context, packageName: String, title: String, content: String) {
        if (!isFlavorSupported(context)) return
        val outcome = PaymentBillParser.parseNotification(packageName, title, content)
        handleOutcome(context, packageName, PaymentBillParser.CHANNEL_NOTIFICATION, outcome)
    }

    private fun handleOutcome(
        context: Context,
        packageName: String,
        channelName: String,
        outcome: ParseOutcome,
    ) {
        val app = context.applicationContext
        val sourceApp = PaymentBillParser.sourceAppForPackage(packageName) ?: packageName
        when (outcome) {
            is ParseOutcome.Ignored -> {
                CaptureDiagnosticsStore.record(
                    app,
                    CaptureDiagnosticRecord(
                        timestampMs = System.currentTimeMillis(),
                        sourceApp = sourceApp,
                        channel = channelName,
                        status = "ignored",
                        reason = outcome.reason,
                        rawSummary = outcome.rawSummary,
                    ),
                )
            }
            is ParseOutcome.Matched -> {
                val bill = outcome.bill
                if (deduplicator.isDuplicate(bill)) {
                    CaptureDiagnosticsStore.record(
                        app,
                        CaptureDiagnosticRecord(
                            timestampMs = bill.timestampMs,
                            sourceApp = bill.sourceApp,
                            channel = bill.channel,
                            status = "deduped",
                            reason = "dedup_60s",
                            rawSummary = bill.rawSummary,
                            amount = bill.amount,
                            merchant = bill.merchant,
                            type = bill.type,
                            payChannel = bill.payChannel,
                        ),
                    )
                    return
                }
                presentBillIsland(app, bill)
            }
        }
    }

    private fun triggerMockPopup(context: Context): Boolean {
        val now = System.currentTimeMillis()
        val idx = mockSequence++ % 3
        val mockBill = when (idx) {
            0 -> ParsedPaymentBill(
                amountCents = 1850L,
                type = "expense",
                merchant = "瑞幸咖啡（模拟账单）",
                payChannel = "微信零钱",
                sourceApp = PaymentBillParser.SOURCE_WECHAT,
                sourceLabel = "微信",
                channel = PaymentBillParser.CHANNEL_MOCK,
                timestampMs = now,
                rawSummary = "[模拟] 微信支付成功 · 瑞幸咖啡 · ¥18.50 · 零钱",
            )
            1 -> ParsedPaymentBill(
                amountCents = 40000L,
                type = "income",
                merchant = "来自 好友转账（模拟）",
                payChannel = "支付宝余额",
                sourceApp = PaymentBillParser.SOURCE_ALIPAY,
                sourceLabel = "支付宝",
                channel = PaymentBillParser.CHANNEL_MOCK,
                timestampMs = now,
                rawSummary = "[模拟] 支付宝收款 · 好友向你转账 · +¥400.00",
            )
            else -> ParsedPaymentBill(
                amountCents = 3280L,
                type = "expense",
                merchant = "美团外卖（模拟账单）",
                payChannel = "花呗",
                sourceApp = PaymentBillParser.SOURCE_ALIPAY,
                sourceLabel = "支付宝",
                channel = PaymentBillParser.CHANNEL_MOCK,
                timestampMs = now,
                rawSummary = "[模拟] 支付宝付款成功 · 美团外卖 · ¥32.80 · 花呗",
            )
        }
        return presentBillIsland(context, mockBill)
    }

    private fun presentBillIsland(context: Context, bill: ParsedPaymentBill): Boolean {
        val app = context.applicationContext
        val config = CapturePrefs.readConfig(app)

        if (!DynamicIslandOverlay.canDrawOverlays(app)) {
            CaptureDiagnosticsStore.record(
                app,
                CaptureDiagnosticRecord(
                    timestampMs = bill.timestampMs,
                    sourceApp = bill.sourceApp,
                    channel = bill.channel,
                    status = "error",
                    reason = "overlay_permission_missing",
                    rawSummary = bill.rawSummary,
                    amount = bill.amount,
                    merchant = bill.merchant,
                    type = bill.type,
                    payChannel = bill.payChannel,
                ),
            )
            return false
        }

        CaptureDiagnosticsStore.record(
            app,
            CaptureDiagnosticRecord(
                timestampMs = bill.timestampMs,
                sourceApp = bill.sourceApp,
                channel = bill.channel,
                status = "matched",
                reason = "popup_shown",
                rawSummary = bill.rawSummary,
                amount = bill.amount,
                merchant = bill.merchant,
                type = bill.type,
                payChannel = bill.payChannel,
            ),
        )

        return DynamicIslandOverlay.show(
            context = app,
            bill = bill,
            durationSec = config.islandDurationSec,
            onConfirm = { confirmation ->
                CaptureDiagnosticsStore.record(
                    app,
                    CaptureDiagnosticRecord(
                        timestampMs = System.currentTimeMillis(),
                        sourceApp = bill.sourceApp,
                        channel = bill.channel,
                        status = "confirmed",
                        reason = "user_confirmed",
                        rawSummary = bill.rawSummary,
                        amount = bill.amount,
                        merchant = bill.merchant,
                        type = confirmation.type,
                        payChannel = confirmation.accountName,
                    ),
                )
                dispatchCommitToDart(app, confirmation)
            },
            onEdit = { confirmation ->
                CaptureDiagnosticsStore.record(
                    app,
                    CaptureDiagnosticRecord(
                        timestampMs = System.currentTimeMillis(),
                        sourceApp = bill.sourceApp,
                        channel = bill.channel,
                        status = "confirmed",
                        reason = "open_edit_draft",
                        rawSummary = bill.rawSummary,
                        amount = bill.amount,
                        merchant = bill.merchant,
                        type = confirmation.type,
                        payChannel = confirmation.accountName,
                    ),
                )
                dispatchEditDraftToDart(app, confirmation)
            },
            onDismiss = { reason ->
                CaptureDiagnosticsStore.record(
                    app,
                    CaptureDiagnosticRecord(
                        timestampMs = System.currentTimeMillis(),
                        sourceApp = bill.sourceApp,
                        channel = bill.channel,
                        status = "dismissed",
                        reason = reason,
                        rawSummary = bill.rawSummary,
                        amount = bill.amount,
                        merchant = bill.merchant,
                        type = bill.type,
                        payChannel = bill.payChannel,
                    ),
                )
            },
        )
    }

    private fun confirmationPayload(c: IslandConfirmation): Map<String, Any?> = mapOf(
        "amount" to c.bill.amount,
        "type" to c.type,
        "merchant" to c.bill.merchant,
        "payChannel" to c.bill.payChannel,
        "sourceApp" to c.bill.sourceApp,
        "sourceLabel" to c.bill.sourceLabel,
        "channel" to c.bill.channel,
        "categoryId" to c.categoryId,
        "accountId" to c.accountId,
        "occurredAtMs" to c.bill.timestampMs,
    )

    private fun dispatchCommitToDart(context: Context, confirmation: IslandConfirmation) {
        val payload = confirmationPayload(confirmation)
        mainHandler.post {
            // 确保单例 FlutterEngine 已拉起（即使进程是被系统刚拉起来运行无障碍服务的）。
            LedgerRuntime.engine(context)
            synchronized(pendingCommits) {
                pendingCommits.addLast(payload)
            }
            flushPendingToDart()
        }
    }

    private fun dispatchEditDraftToDart(context: Context, confirmation: IslandConfirmation) {
        val payload = confirmationPayload(confirmation)
        mainHandler.post {
            pendingEditDraft = payload
            LedgerRuntime.engine(context)
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                // 启动失败仍保留待消费草稿。
            }
            flushPendingToDart()
        }
    }

    private fun flushPendingToDart() {
        mainHandler.post {
            val ch = channel
            if (!dartReady || ch == null) return@post
            while (true) {
                val next = synchronized(pendingCommits) {
                    if (pendingCommits.isEmpty()) null else pendingCommits.removeFirst()
                } ?: break
                ch.invokeMethod("commitCapturedBill", next)
            }
            val draft = pendingEditDraft
            if (draft != null) {
                pendingEditDraft = null
                ch.invokeMethod("openEditDraft", draft)
            }
        }
    }

    private fun readPermissionStatus(context: Context): Map<String, Any> {
        val supported = isFlavorSupported(context)
        val accessibilityEnabled = isAccessibilityServiceEnabledInSettings(context)
        val accessibilityRunning = PaymentAccessibilityService.isRunning
        val nlsEnabled = isNotificationListenerEnabledInSettings(context)
        val nlsConnected = PaymentNotificationListenerService.isConnected
        val overlayGranted = DynamicIslandOverlay.canDrawOverlays(context)
        val batteryIgnored = isIgnoringBatteryOptimizations(context)

        return mapOf(
            "supported" to supported,
            "accessibilityEnabled" to accessibilityEnabled,
            "accessibilityRunning" to accessibilityRunning,
            "notificationListenerEnabled" to nlsEnabled,
            "notificationListenerConnected" to nlsConnected,
            "overlayGranted" to overlayGranted,
            "batteryOptimizationIgnored" to batteryIgnored,
        )
    }

    private fun isAccessibilityServiceEnabledInSettings(context: Context): Boolean {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val flat = ComponentName(context, PaymentAccessibilityService::class.java).flattenToString()
        val shortFlat = ComponentName(context, PaymentAccessibilityService::class.java).flattenToShortString()
        return enabledServices.split(':').any { it.equals(flat, true) || it.equals(shortFlat, true) }
    }

    private fun isNotificationListenerEnabledInSettings(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: return false
        val fullName = ComponentName(context, PaymentNotificationListenerService::class.java).flattenToString()
        val shortName = ComponentName(context, PaymentNotificationListenerService::class.java).flattenToShortString()
        return flat.split(':').any {
            it.equals(fullName, true) || it.equals(shortName, true) || it.contains(context.packageName)
        }
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    private fun openSettingsIntent(context: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
        }
    }

    private fun openBatterySettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val requestIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(requestIntent)
                return
            } catch (_: Exception) {
                // 部分定制 ROM 拦截直弹，回退到电池优化列表。
            }
            val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(listIntent)
                return
            } catch (_: Exception) {
                // 再回退应用详情页。
            }
        }
        openSettingsIntent(
            context,
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }
}
