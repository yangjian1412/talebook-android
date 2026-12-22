package com.talebook.app.update

import com.google.gson.annotations.SerializedName
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 从 GitHub Releases 读到的最新一版。 */
data class ReleaseInfo(
    val version: String,
    val pageUrl: String,
    val apkUrl: String
)

/** 检查更新的结果；「已是最新」和「有新版本」都算查成功。 */
sealed class UpdateCheckResult {
    data class UpToDate(val current: String) : UpdateCheckResult()
    data class NewRelease(val info: ReleaseInfo) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

/**
 * 检查 GitHub 上有没有更新的一版（3.4.6）。
 *
 * 发版时 tag 叫 `vX.Y.Z-release`、Release 标题叫 `vX.Y.Z`，所以比较用 tag 里的
 * 数字段：`v3.4.6-release` → [3,4,6]，跟本机 versionName 按段比数值，
 * beta / v2 / v3 这类后缀不参与（跟 3.4.3 比 3.4.3v2 视为同一级）。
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
        @SerializedName("browser_download_url") val downloadUrl: String = ""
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
                apkUrl = apk?.downloadUrl.orEmpty()
            )
        )
    }

    /** tag 里的数字段（v3.4.6-release → 3.4.6），页面文案用。 */
    private fun displayVersion(tag: String): String =
        versionNumbers(tag).joinToString(".").ifBlank { tag.removePrefix("v") }

    private fun versionNumbers(tag: String): List<Int> =
        Regex("""\d+(\.\d+)*""").find(tag)?.value?.split('.')?.mapNotNull { it.toIntOrNull() }.orEmpty()

    /** 按段比数值，短的缺的段当 0；后缀（beta、v2 那些）不参与比较。 */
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
