package top.talyra42.verifin.capture

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 微信 / 支付宝通知兜底采集服务（仅 github flavor 声明）。
 * 覆盖自动扣款、支付宝推送、微信收款助手及后台支付场景。
 */
class PaymentNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        val pkg = posted.packageName ?: return
        if (pkg != PaymentBillParser.PKG_WECHAT && pkg != PaymentBillParser.PKG_ALIPAY) {
            return
        }
        // 跳过“微信正在后台运行”等常驻状态通知。
        if (posted.isOngoing) {
            return
        }
        if (!CapturePrefs.isPackageCaptureEnabled(this, pkg)) {
            return
        }

        val extras = posted.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()

        val body = listOf(bigText, text, subText)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")

        if (title.isBlank() && body.isBlank()) {
            return
        }

        AutoCaptureRuntime.onNotificationCaptured(this, pkg, title, body)
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isConnected: Boolean = false
            private set

        /**
         * 解决 OriginOS 等国产 ROM 后台回收后通知监听“已授权但断连”的问题。
         */
        fun requestRebindSafe(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            return try {
                requestRebind(
                    ComponentName(
                        context.applicationContext,
                        PaymentNotificationListenerService::class.java,
                    ),
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
