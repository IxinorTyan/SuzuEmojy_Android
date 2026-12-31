package com.suzu.test.ime.sender

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.suzu.test.BuildConfig
import com.suzu.test.ime.diag.DebugSendTestConfig
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.log.TestLog

/** Android grants outlive an IME instance. Only the newest grant to a recipient may expire it. */
internal object ImageUriGrants {
    private const val READ_FLAG = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val handler = Handler(Looper.getMainLooper())
    private val active = mutableMapOf<Uri, MutableMap<String, String>>()

    fun grant(context: Context, targetPkg: String, image: PreparedImage) {
        val record = image.diagnostic
        val uri = image.uri
        try {
            record.targetUid = if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageUid(targetPkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") context.packageManager.getPackageUid(targetPkg, 0)
            }
            record.uidResult = "SUCCESS"
        } catch (e: Exception) {
            record.uidResult = "FAILED"
            record.uidExceptionType = e::class.java.name
            record.uidExceptionMessage = e.message
            record.uidExceptionStack = android.util.Log.getStackTraceString(e)
        }
        record.permissionBefore = checkPermission(context, uri, record.targetUid)
        try {
            val app = context.applicationContext
            synchronized(active) {
                app.grantUriPermission(targetPkg, uri, READ_FLAG)
                active.getOrPut(uri) { mutableMapOf() }[targetPkg] = record.eventId
            }
            record.grantCall = "SUCCESS"
            val skipCleanup = !record.isolatedExperiment && record.source != "独立 IME 桥接实验" && BuildConfig.DEBUG &&
                DebugSendTestConfig.isSkipProviderDiagnosticAndCleanupEnabled(app)
            if (skipCleanup) TestLog.i("ImageSender", "[$uri] DEBUG测试开关已开启，跳过撤销授权及临时文件清理")
            handler.postDelayed({ expire(app, targetPkg, image, skipCleanup) }, 60_000L)
        } catch (e: Exception) {
            record.grantCall = "FAILED"
            record.grantException = exceptionText(e)
        }
        record.permissionAfter = checkPermission(context, uri, record.targetUid)
        ImageSendDiagnostics.update(record)
    }

    fun checkPermission(context: Context, uri: Uri, uid: Int?): String {
        if (uid == null) return "UNKNOWN"
        return when (context.checkUriPermission(uri, -1, uid, READ_FLAG)) {
            PackageManager.PERMISSION_GRANTED -> "GRANTED"
            PackageManager.PERMISSION_DENIED -> "DENIED"
            else -> "UNKNOWN"
        }
    }

    private fun expire(context: Context, targetPkg: String, image: PreparedImage, skipCleanup: Boolean) {
        val (uri, file, _, record, deleteFile) = image
        try {
            synchronized(active) {
                val recipients = active[uri] ?: return
                if (recipients[targetPkg] != record.eventId) return
                recipients.remove(targetPkg)
                if (recipients.isEmpty()) active.remove(uri)
                if (skipCleanup) return
                val beforeExists = file.exists()
                val beforeLength = file.length()
                context.revokeUriPermission(targetPkg, uri, READ_FLAG)
                ImageSendDiagnostics.recordCleanup(
                    record.eventId, uri, file, "60秒定时清理：revokeUriPermission",
                    beforeExists, beforeLength, "REVOKE_SUCCESS"
                )
                if (deleteFile && recipients.isEmpty() && file.exists()) {
                    val length = file.length()
                    val deleted = file.delete()
                    ImageSendDiagnostics.recordCleanup(
                        record.eventId, uri, file, "60秒定时清理：临时文件 delete()",
                        true, length, if (deleted) "DELETE_SUCCESS" else "DELETE_FAILED"
                    )
                }
            }
        } catch (e: Exception) {
            record.revokeOrDelete += "\neventId=${record.eventId}, uri=$uri, filePath=${file.absolutePath}, " +
                "time=${System.currentTimeMillis()}, reason=60秒定时清理异常, exception=${exceptionText(e)}"
            ImageSendDiagnostics.update(record)
        }
    }
}
