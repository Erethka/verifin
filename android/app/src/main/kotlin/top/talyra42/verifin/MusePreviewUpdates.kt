package top.talyra42.verifin

import org.json.JSONArray

internal object MusePreviewUpdates {
    const val applicationId = "top.talyra42.verifin.musepreview"
    const val releaseTag = "muse-preview"

    private val apkName = Regex("""verifin-muse-preview-([1-9][0-9]*)-arm64\.apk""")

    data class Asset(val versionCode: Int, val url: String)

    fun latestAsset(assets: JSONArray): Asset? =
        (0 until assets.length()).mapNotNull { index ->
            val asset = assets.optJSONObject(index) ?: return@mapNotNull null
            val code = apkName.matchEntire(asset.optString("name"))
                ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val url = asset.optString("browser_download_url")
            if (asset.optString("state") == "uploaded" && url.isNotBlank()) Asset(code, url) else null
        }.maxByOrNull(Asset::versionCode)
}
