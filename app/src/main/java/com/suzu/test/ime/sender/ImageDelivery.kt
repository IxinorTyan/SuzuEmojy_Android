package com.suzu.test.ime.sender

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.InputConnection
import com.suzu.test.accessibility.TestAccessibilityService
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.log.TestLog
import com.suzu.test.share.SharePreferences
import com.suzu.test.share.ShareTargets
import java.io.File

internal data class PreparedImage(
    val uri: Uri,
    val file: File,
    val mimeType: String,
    val diagnostic: ImageSendDiagnostics.Record,
    val deleteFileOnCleanup: Boolean
)

/** Android delivery primitives. Only ImageSender decides when another route is allowed. */
internal class ImageDelivery(private val context: Context) {
    companion object {
        const val COMMAND = "com.sogou.inputmethod.exp.commit"
        private const val MODULE = "ImageSender"
    }

    fun commit(ic: InputConnection, image: PreparedImage): Boolean {
        val command = Bundle().apply { putParcelable("EXP_PATH_URI", image.uri) }
        image.diagnostic.bundleUriMatches = command.getParcelable<Uri>("EXP_PATH_URI") == image.uri
        ic.beginBatchEdit()
        return try {
            ic.performPrivateCommand(COMMAND, command)
        } finally {
            ic.endBatchEdit()
        }
    }

    fun stageClipboard(result: PreparedImage): () -> Unit {
        val record = result.diagnostic
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val originalClip = try { clipboard?.primaryClip } catch (_: Exception) { null }
        val clipData = ClipData(
            ClipDescription("suzu_ime_image", arrayOf(result.mimeType)),
            ClipData.Item(result.uri)
        )
        try {
            clipboard?.setPrimaryClip(clipData)
        } catch (e: Exception) {
            record.clipboardSetException = exceptionText(e)
        }

        return { restoreClipboardIfUnchanged(clipboard, originalClip, result.uri) }
    }

    fun paste(ic: InputConnection?, record: ImageSendDiagnostics.Record) {
        record.inputConnection = if (ic == null) "NULL" else "正常"
        if (ic == null) {
            record.pasteException = "InputConnection 为 null"
        } else {
            try {
                record.pasteResult = ic.performContextMenuAction(android.R.id.paste)
            } catch (e: Exception) {
                record.pasteException = exceptionText(e)
            }
        }
        ImageSendDiagnostics.update(record)
    }

    fun share(prepared: PreparedImage, targetPkg: String, useSystemChooser: Boolean): Boolean {
        val record = prepared.diagnostic
        val shareIntent = ShareTargets.imageIntent(prepared.uri, prepared.mimeType, "suzu_image")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            val packageManager = context.packageManager
            val baseIntent = if (useSystemChooser) shareIntent
                else ShareTargets.forwardingIntent(packageManager, shareIntent, targetPkg)
            val resolved = baseIntent.resolveActivity(packageManager)
                ?: throw IllegalStateException("没有可处理图片分享的 Activity: $targetPkg")
            val launchIntent = if (useSystemChooser) {
                SharePreferences.launchIntent(context, baseIntent).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                baseIntent
            }

            if (!useSystemChooser) {
                TestAccessibilityService.instance?.armShareCardAutomation(targetPkg)
            }
            context.startActivity(launchIntent)
            val entry = resolved.className
            record.branch = if (useSystemChooser) {
                if (SharePreferences.targets(context).isEmpty()) "系统分享选择器" else "常用应用分享"
            } else {
                "H1β 直发 -> 通道B 发送给朋友/好友"
            }
            record.commandName = if (useSystemChooser) {
                "ACTION_SEND(defaultSharePackages=${SharePreferences.targets(context).map { it.packageName }})"
            } else {
                "Intent.ACTION_SEND(component=$entry)"
            }
            ImageSendDiagnostics.update(record)
            TestLog.i(
                MODULE,
                if (useSystemChooser) {
                    "[${record.eventId}] 已拉起分享：${SharePreferences.targetLabel(context)}"
                } else {
                    "[${record.eventId}] H1β 降级：已拉起目标应用好友分享入口 " +
                        "($targetPkg/$entry)"
                }
            )
            return true
        } catch (e: Exception) {
            record.branch = "H1β 直发 -> 通道B 发送给朋友/好友（失败）"
            record.commandName = "Intent.ACTION_SEND(targetPackage=$targetPkg)"
            record.commandException = exceptionText(e)
            ImageSendDiagnostics.update(record)
            TestLog.e(MODULE, "[${record.eventId}] 拉起目标应用好友分享入口失败: ${e.message}", e)
            return false
        }
    }

    private fun restoreClipboardIfUnchanged(clipboard: ClipboardManager?, originalClip: ClipData?, contentUri: Uri) {
        try {
            val currentClip = clipboard?.primaryClip
            val currentUri = currentClip?.let { if (it.itemCount > 0) it.getItemAt(0).uri else null }
            if (currentUri == contentUri && originalClip != null) clipboard.setPrimaryClip(originalClip)
        } catch (e: Exception) {
            TestLog.w(MODULE, "恢复剪贴板过程异常: ${e.message}")
        }
    }
}

internal fun exceptionText(e: Exception): String =
    "${e::class.java.name}: ${e.message}\n${android.util.Log.getStackTraceString(e)}"
