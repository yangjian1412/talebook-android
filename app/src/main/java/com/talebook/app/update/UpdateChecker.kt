package com.talebook.app.update

import com.google.gson.annotations.SerializedName
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 从 GitHub Releases 读到的最新一版。 */
data class ReleaseInfo(
    val version: String,
    val pageUrl: String,
    val apkUrl: String,
    /** 安装包字节数（GitHub 上记的），只用来在弹窗里显示大小、下载进度兜底；拿不到是 0。 */
    val sizeBytes: Long = 0L
)

/** 检查更新的结果；「已是最新」和「有新版本」都算查成功。 */
sealed class UpdateCheckResult {
    data class UpToDate(val current: String) : UpdateCheckResult()
    data class NewRelease(val info: ReleaseInfo) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

/**
 * 检查 GitHub 上有没有更新的一版（3.4.6，3.4.7 补上 vN 后缀比较）。
 *
 * 发版时 tag 叫 `vX.Y.Z-release` 或 `vX.Y.ZvN-release`、Release 标题叫 `vX.Y.Z`，
 * 比较用 tag 里的数字段加 vN 后缀段：`v3.4.7-release` → [3,4,7,0]，
 * 带后缀的如 `v3.4.3v2-release` → [3,4,3,2]，跟本机 versionName 按段比数值。
 * 项目发过 3.4.3v2 / 3.4.3v3，所以后缀必须参与，否则 3.4.3v2 和 3.4.3 会算成同一版。
 * GitHub 未登录限流 60 次/小时，手动点一下查一次用不完。
 */
object UpdateChecker {

    const val REPO_URL = "https://github.com/yangjian1412/talebook-android"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/yangjian1412/talebook-android/releases/latest"

    private data class GitHubRelease(
        @SerializedName("tag_name") val tagName: String = "",
        @SerializedName("html_url") val htmlUrl: String = "",
        @SerializedName("assets") val assets: List<GitHubAsset> = emptyList()
    )

    private data class GitHubAsset(
        @SerializedName("name") val name: String = "",
        @SerializedName("browser_download_url") val downloadUrl: String = "",
        @SerializedName("size") val size: Long = 0L
    )

    private val gson by lazy { com.google.gson.Gson() }

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** 阻塞调用，放 Dispatchers.IO 上跑。 */
    fun check(currentVersion: String): UpdateCheckResult {
        val request = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "talebook-android")
            .get()
            .build()
        val body = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return UpdateCheckResult.Failed("GitHub 返回 ${response.code}")
                response.body?.string().orEmpty()
            }
        } catch (error: Exception) {
            return UpdateCheckResult.Failed("连不上 GitHub：${error.message ?: error.javaClass.simpleName}")
        }
        val release = runCatching { gson.fromJson(body, GitHubRelease::class.java) }.getOrNull()
        if (release == null || release.tagName.isBlank()) {
            return UpdateCheckResult.Failed("没读懂 GitHub 的返回")
        }
        val latest = release.tagName
        if (!isNumericallyNewer(latest, currentVersion)) {
            return UpdateCheckResult.UpToDate(currentVersion)
        }
        val apk = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
        return UpdateCheckResult.NewRelease(
            ReleaseInfo(
                version = displayVersion(latest),
                pageUrl = release.htmlUrl.ifBlank { REPO_URL },
                apkUrl = apk?.downloadUrl.orEmpty(),
                sizeBytes = apk?.size ?: 0L
            )
        )
    }

    private val VERSION_PATTERN = Regex("""(\d+(?:\.\d+)*)(?:v(\d+))?""", RegexOption.IGNORE_CASE)

    /** 页面文案用的版本号：v3.4.3v2-release → 3.4.3v2。 */
    private fun displayVersion(tag: String): String =
        tag.trim().removePrefix("v").removeSuffix("-release").ifBlank { tag.removePrefix("v") }

    /** 版本号折成数字段，vN 后缀也占一段：3.4.7 → [3,4,7,0]，3.4.3v2 → [3,4,3,2]。认不出来返回空。 */
    private fun versionNumbers(tag: String): List<Int> {
        val match = VERSION_PATTERN.find(tag) ?: return emptyList()
        val main = match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
        val suffix = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        return main + suffix
    }

    /** 按段比数值，缺的段当 0（3.4.3v2 > 3.4.3 > 3.4.2）。 */
    fun isNumericallyNewer(candidate: String, current: String): Boolean {
        val a = versionNumbers(candidate)
        val b = versionNumbers(current)
        if (a.isEmpty() || b.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }
}
