package top.talyra42.verifin.capture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CaptureDiagnosticRecord(
    val timestampMs: Long,
    val sourceApp: String,
    val channel: String,
    val status: String, // "matched" | "ignored" | "deduped" | "confirmed" | "dismissed" | "error"
    val reason: String,
    val rawSummary: String,
    val amount: Double? = null,
    val merchant: String? = null,
    val type: String? = null,
    val payChannel: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestampMs", timestampMs)
        put("sourceApp", sourceApp)
        put("channel", channel)
        put("status", status)
        put("reason", reason)
        put("rawSummary", rawSummary)
        if (amount != null) put("amount", amount)
        if (merchant != null) put("merchant", merchant)
        if (type != null) put("type", type)
        if (payChannel != null) put("payChannel", payChannel)
    }

    fun toMap(): Map<String, Any?> = mapOf(
        "timestampMs" to timestampMs,
        "sourceApp" to sourceApp,
        "channel" to channel,
        "status" to status,
        "reason" to reason,
        "rawSummary" to rawSummary,
        "amount" to amount,
        "merchant" to merchant,
        "type" to type,
        "payChannel" to payChannel,
    )

    companion object {
        fun fromJson(obj: JSONObject): CaptureDiagnosticRecord = CaptureDiagnosticRecord(
            timestampMs = obj.optLong("timestampMs", 0L),
            sourceApp = obj.optString("sourceApp", ""),
            channel = obj.optString("channel", ""),
            status = obj.optString("status", ""),
            reason = obj.optString("reason", ""),
            rawSummary = obj.optString("rawSummary", ""),
            amount = if (obj.has("amount") && !obj.isNull("amount")) obj.optDouble("amount") else null,
            merchant = obj.optString("merchant").takeIf { it.isNotEmpty() },
            type = obj.optString("type").takeIf { it.isNotEmpty() },
            payChannel = obj.optString("payChannel").takeIf { it.isNotEmpty() },
        )
    }
}

/**
 * 环形保存最近 20 条原始抓取与解析结果，方便用户在设置页直接看到真实抓取情况。
 */
object CaptureDiagnosticsStore {
    private const val PREFS_NAME = "auto_capture_diag_v1"
    private const val KEY_RECORDS = "records"
    private const val MAX_RECORDS = 20

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun record(context: Context, entry: CaptureDiagnosticRecord) {
        val current = readAll(context).toMutableList()
        // 避免无障碍高频内容变化把 20 条日志刷满同一条未匹配页面：
        // 若最新一条同为 ignored 且来源/原因/摘要完全相同且间隔在 4 秒内，仅更新时间戳。
        val head = current.firstOrNull()
        if (head != null &&
            head.status == "ignored" &&
            entry.status == "ignored" &&
            head.sourceApp == entry.sourceApp &&
            head.channel == entry.channel &&
            head.reason == entry.reason &&
            head.rawSummary == entry.rawSummary &&
            entry.timestampMs - head.timestampMs < 4_000L
        ) {
            current[0] = entry
        } else {
            current.add(0, entry)
        }
        val trimmed = current.take(MAX_RECORDS)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        prefs(context).edit().putString(KEY_RECORDS, arr.toString()).apply()
    }

    @Synchronized
    fun readAll(context: Context): List<CaptureDiagnosticRecord> {
        val raw = prefs(context).getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(CaptureDiagnosticRecord.fromJson(obj))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_RECORDS).apply()
    }
}
