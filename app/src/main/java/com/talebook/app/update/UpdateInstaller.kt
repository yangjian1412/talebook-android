package com.talebook.app.update

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/** 一次应用内下载的状态（把 DownloadManager 的查询结果归一一下）。 */
sealed interface ApkDownloadState {
    data object Pending : ApkDownloadState
    /** [percent] 是 0–100，总量还没报上来时是 -1。 */
    data class Running(val percent: Int) : ApkDownloadState
    data object Done : ApkDownloadState
    data class Failed(val message: String) : ApkDownloadState
}

/**
 * 应用内下载新版本并交给系统安装器（3.4.7）。
 *
 * 用系统 DownloadManager：进度通知栏里也有、自动跟 GitHub 的 302 跳转、存
 * App 自己的外部目录（Android/data/<包名>/files/Download/）不要存储权限。
 * 下完先核对包名和签名跟本机 App 一致（不一致装了也会失败，或被当成另一个 App），
 * 再经 FileProvider 交给系统安装器；没给「安装未知应用」权限的带去授权页。
 */
object UpdateInstaller {

    private const val APK_MIME = "application/vnd.android.package-archive"

    /** 下载落盘的位置（跟 [DownloadManager.Request.setDestinationInExternalFilesDir] 写的是同一个）。 */
    fun apkFile(context: Context, release: ReleaseInfo): File? {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        return File(dir, apkFileName(release))
    }

    private fun apkFileName(release: ReleaseInfo): String = "talebook-${release.version}.apk"

    /** 加入下载队列，返回下载 id；地址为空或者没有下载服务返回 null。 */
    fun enqueue(context: Context, release: ReleaseInfo): Long? {
        val url = release.apkUrl.ifBlank { return null }
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val target = apkFile(context, release) ?: return null
        // 同一个版本下过（上次失败/校验不过）再下：先把旧文件删掉，否则 DownloadManager 报文件已存在。
        runCatching { target.delete() }
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("Talebook v${release.version}")
            .setDescription("正在下载新版本")
            .setMimeType(APK_MIME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, apkFileName(release))
        return runCatching { dm.enqueue(request) }.getOrNull()
    }

    /** 查一次下载状态。 */
    fun query(context: Context, id: Long): ApkDownloadState {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return ApkDownloadState.Failed("系统下载服务不可用")
        return runCatching {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (!cursor.moveToFirst()) return@use ApkDownloadState.Failed("下载任务已不在")
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> ApkDownloadState.Done
                    DownloadManager.STATUS_FAILED -> {
                        val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        ApkDownloadState.Failed(failureText(reason))
                    }
                    DownloadManager.STATUS_PENDING -> ApkDownloadState.Pending
                    else -> {
                        val done = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        ApkDownloadState.Running(if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1)
                    }
                }
            } ?: ApkDownloadState.Failed("系统下载服务不可用")
        }.getOrElse { ApkDownloadState.Failed("查询下载进度失败") }
    }

    private fun failureText(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不足"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "存储不可用"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "目标文件已存在"
        DownloadManager.ERROR_CANNOT_RESUME -> "下载被中断"
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_TOO_MANY_REDIRECTS,
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE, DownloadManager.ERROR_FILE_ERROR -> "网络错误"
        in 400..599 -> "服务器返回 $reason"
        else -> "下载失败（错误 $reason）"
    }

    /** 下载完的包能不能装：包名和签名都得跟当前安装的这个 App 一致。 */
    fun verifyDownloaded(context: Context, release: ReleaseInfo): Boolean = runCatching {
        val apk = apkFile(context, release)
        if (apk == null || !apk.isFile || apk.length() == 0L) return@runCatching false
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, signingFlags()) ?: return@runCatching false
        val archiveDigest = signerDigest(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.signingInfo?.apkContentsSigners
            else @Suppress("DEPRECATION") archive.signatures
        )
        val currentDigest = signerDigest(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
            }
        )
        archive.packageName == context.packageName && archiveDigest != null && archiveDigest == currentDigest
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    private fun signerDigest(signatures: Array<Signature>?): String? {
        val sig = signatures?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256")
            .digest(sig.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** 有没有「安装未知应用」权限（Android 8+）。 */
    fun canRequestInstall(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 打开本应用的「安装未知应用」授权页。 */
    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    /** 把下好的安装包交给系统安装器；调不起来返回 false。 */
    fun openInstaller(context: Context, release: ReleaseInfo): Boolean = runCatching {
        val apk = apkFile(context, release) ?: return@runCatching false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
