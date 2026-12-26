package top.talyra42.verifin.capture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class AutoCaptureConfig(
    val enabled: Boolean = false,
    val wechatEnabled: Boolean = true,
    val alipayEnabled: Boolean = true,
    val islandDurationSec: Int = 15,
)

data class CatalogItem(
    val id: String,
    val name: String,
    val type: String = "", // category: "expense" | "income"; account: ""
)

/**
 * 自动识账原生配置与目录快照存储。
 *
 * 使用独立的 SharedPreferences 名称 `"auto_capture_v1"`，与历史已清理的 `"payment_capture"` 隔离。
 */
object CapturePrefs {
    private const val PREFS_NAME = "auto_capture_v1"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_WECHAT_ENABLED = "wechat_enabled"
    private const val KEY_ALIPAY_ENABLED = "alipay_enabled"
    private const val KEY_ISLAND_DURATION_SEC = "island_duration_sec"
    private const val KEY_CATEGORIES_JSON = "categories_json"
    private const val KEY_ACCOUNTS_JSON = "accounts_json"
    private const val KEY_DEFAULT_ACCOUNT_ID = "default_account_id"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readConfig(context: Context): AutoCaptureConfig {
        val p = prefs(context)
        return AutoCaptureConfig(
            enabled = p.getBoolean(KEY_ENABLED, false),
            wechatEnabled = p.getBoolean(KEY_WECHAT_ENABLED, true),
            alipayEnabled = p.getBoolean(KEY_ALIPAY_ENABLED, true),
            islandDurationSec = p.getInt(KEY_ISLAND_DURATION_SEC, 15).coerceIn(8, 30),
        )
    }

    fun writeConfig(context: Context, config: AutoCaptureConfig) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putBoolean(KEY_WECHAT_ENABLED, config.wechatEnabled)
            .putBoolean(KEY_ALIPAY_ENABLED, config.alipayEnabled)
            .putInt(KEY_ISLAND_DURATION_SEC, config.islandDurationSec.coerceIn(8, 30))
            .apply()
    }

    fun isPackageCaptureEnabled(context: Context, packageName: String): Boolean {
        val cfg = readConfig(context)
        if (!cfg.enabled) return false
        return when (packageName) {
            PaymentBillParser.PKG_WECHAT -> cfg.wechatEnabled
            PaymentBillParser.PKG_ALIPAY -> cfg.alipayEnabled
            else -> false
        }
    }

    fun saveCatalog(
        context: Context,
        categories: List<CatalogItem>,
        accounts: List<CatalogItem>,
        defaultAccountId: String?,
    ) {
        val catArray = JSONArray()
        categories.forEach { item ->
            catArray.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("type", item.type),
            )
        }
        val accArray = JSONArray()
        accounts.forEach { item ->
            accArray.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name),
            )
        }
        prefs(context).edit()
            .putString(KEY_CATEGORIES_JSON, catArray.toString())
            .putString(KEY_ACCOUNTS_JSON, accArray.toString())
            .putString(KEY_DEFAULT_ACCOUNT_ID, defaultAccountId ?: "")
            .apply()
    }

    fun readCategories(context: Context, entryType: String): List<CatalogItem> {
        val raw = prefs(context).getString(KEY_CATEGORIES_JSON, null)
        val parsed = parseItems(raw).filter { it.type == entryType }
        if (parsed.isNotEmpty()) return parsed
        return if (entryType == "income") {
            listOf(
                CatalogItem("salary", "工资", "income"),
                CatalogItem("bonus", "奖金", "income"),
                CatalogItem("other_income", "其他收入", "income"),
            )
        } else {
            listOf(
                CatalogItem("dining", "餐饮", "expense"),
                CatalogItem("shopping", "购物", "expense"),
                CatalogItem("transport", "交通", "expense"),
                CatalogItem("daily", "日用", "expense"),
                CatalogItem("entertainment", "娱乐", "expense"),
            )
        }
    }

    fun readAccounts(context: Context): List<CatalogItem> {
        val raw = prefs(context).getString(KEY_ACCOUNTS_JSON, null)
        return parseItems(raw)
    }

    fun readDefaultAccountId(context: Context): String {
        return prefs(context).getString(KEY_DEFAULT_ACCOUNT_ID, "") ?: ""
    }

    /**
     * 根据商户关键词快速给出本地分类初选（用户仍可在灵动岛展开态一键切换）。
     */
    fun suggestCategory(
        context: Context,
        entryType: String,
        merchant: String,
    ): CatalogItem {
        val categories = readCategories(context, entryType)
        val lower = merchant.lowercase()
        val keywordPairs = if (entryType == "income") {
            listOf(
                listOf("工资", "薪资", "发薪") to listOf("工资", "薪资", "salary"),
                listOf("奖金", "分红", "补贴") to listOf("奖金", "bonus"),
                listOf("退款", "退回") to listOf("退款", "其他"),
            )
        } else {
            listOf(
                listOf("咖啡", "瑞幸", "星巴克", "奶茶", "霸王茶姬", "喜茶", "蜜雪", "餐", "饭", "面", "粉", "麦当劳", "肯德基", "美团外卖", "饿了么", "烧烤", "火锅", "食堂", "面包", "烘焙") to listOf("餐饮", "美食", "饮食", "dining", "food"),
                listOf("滴滴", "打车", "出行", "高德", "地铁", "公交", "铁路", "12306", "加油", "充电", "停车", "高速", "航空", "单车") to listOf("交通", "出行", "transport"),
                listOf("京东", "淘宝", "天猫", "拼多多", "抖音", "超市", "便利店", "7-11", "罗森", "全家", "盒马", "山姆", "屈臣氏", "百货", "商城", "服饰", "优衣库") to listOf("购物", "超市", "日用", "shopping"),
                listOf("电影", "猫眼", "淘票票", "游戏", "steam", "网易云", "腾讯视频", "爱奇艺", "b站", "哔哩哔哩", "ktv", "台球") to listOf("娱乐", "休闲", "entertainment"),
                listOf("电费", "水费", "燃气", "话费", "宽带", "移动", "联通", "电信", "物业", "房租") to listOf("居住", "通讯", "水电", "日用", "housing"),
                listOf("药房", "医院", "诊所", "体检", "医疗", "大药房") to listOf("医疗", "健康", "medical"),
            )
        }

        for ((merchantKeys, catKeys) in keywordPairs) {
            if (merchantKeys.any { lower.contains(it) }) {
                val hit = categories.firstOrNull { cat ->
                    val nameLower = cat.name.lowercase()
                    val idLower = cat.id.lowercase()
                    catKeys.any { nameLower.contains(it) || idLower.contains(it) }
                }
                if (hit != null) return hit
            }
        }
        return categories.first()
    }

    /**
     * 根据支付渠道智能匹配已有账户，匹配不到时回退到默认账户或首个账户。
     */
    fun suggestAccount(
        context: Context,
        payChannel: String,
        sourceApp: String,
    ): CatalogItem? {
        val accounts = readAccounts(context)
        if (accounts.isEmpty()) return null
        val channelLower = payChannel.lowercase()

        // 1. 精确匹配银行卡尾号或渠道名
        val last4 = Regex("""\d{4}""").find(payChannel)?.value
        if (last4 != null) {
            accounts.firstOrNull { it.name.contains(last4) }?.let { return it }
        }
        val directTokens = listOf("花呗", "余额宝", "零钱通", "零钱", "微信", "支付宝") +
            listOf("招商", "工商", "建设", "农业", "中国银行", "交通", "邮储", "中信", "平安", "兴业", "民生", "光大", "浦发", "广发")
        for (token in directTokens) {
            if (channelLower.contains(token.lowercase())) {
                accounts.firstOrNull { it.name.lowercase().contains(token.lowercase()) }
                    ?.let { return it }
            }
        }

        // 2. 按支付应用回退匹配账户
        val appToken = if (sourceApp == PaymentBillParser.SOURCE_WECHAT) "微信" else "支付宝"
        accounts.firstOrNull { it.name.contains(appToken) }?.let { return it }

        // 3. 回退默认账户或首个账户
        val defaultId = readDefaultAccountId(context)
        if (defaultId.isNotEmpty()) {
            accounts.firstOrNull { it.id == defaultId }?.let { return it }
        }
        return accounts.first()
    }

    private fun parseItems(raw: String?): List<CatalogItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val name = obj.optString("name")
                    if (id.isNotBlank() && name.isNotBlank()) {
                        add(CatalogItem(id = id, name = name, type = obj.optString("type")))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
