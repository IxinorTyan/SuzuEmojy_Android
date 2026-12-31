package com.suzu.test.ime.sender

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.pm.PackageManager
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import com.suzu.test.BuildConfig
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.diag.DebugSendTestConfig
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.log.TestLog
import com.suzu.test.resource.StaticSendCache
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class ImageSender(private val context: Context) {
    companion object {
        private const val MODULE = "ImageSender"
        private const val READ_FLAG = Intent.FLAG_GRANT_READ_URI_PERMISSION
        private const val FALLBACK_CHECK_DELAY_MS = 100L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val actionExecutor = Executors.newSingleThreadExecutor()
    private val delivery = ImageDelivery(context)
    private data class ActiveGrant(
        val uri: Uri,
        val targetPkg: String?,
        val file: File,
        val createTime: Long,
        val eventId: String
    )
    private val normalGrantTracker = ConcurrentHashMap<Uri, ActiveGrant>()

    /** Prepare a GIF for the authenticated WeChat sender; no sharing or paste fallback. */
    internal fun prepareWechatImage(
        item: ImageItem,
        onPrepared: (Uri, File, ImageSendDiagnostics.Record) -> Unit,
        onError: (Exception) -> Unit
    ) {
        actionExecutor.execute {
            try {
                val prepared = prepareValidatedUri(
                    item, "com.tencent.mm", "com.tencent.mm", "微信新协议",
                    isolatedExperiment = BuildConfig.WECHAT_SEND_EXPERIMENT, forceGif = true
                )
                mainHandler.post { onPrepared(prepared.uri, prepared.file, prepared.diagnostic) }
            } catch (e: Exception) {
                TestLog.e(MODULE, "微信图片准备失败", e)
                mainHandler.post { onError(e) }
            }
        }
    }

    /**
     * 白名单目标不走目标应用专用协议，直接交给系统分享选择器。
     */
    fun executeSystemChooser(
        item: ImageItem,
        targetPkg: String,
        editorInfoPackage: String? = targetPkg,
        onSuccess: () -> Unit
    ) = prepareShare(item, targetPkg, editorInfoPackage, useSystemChooser = true, onSuccess)

    fun executeDirectShare(
        item: ImageItem,
        targetPkg: String,
        editorInfoPackage: String? = targetPkg,
        onSuccess: () -> Unit
    ) = prepareShare(item, targetPkg, editorInfoPackage, useSystemChooser = false, onSuccess)

    private fun prepareShare(
        item: ImageItem, targetPkg: String, editorInfoPackage: String?, useSystemChooser: Boolean,
        onSuccess: () -> Unit
    ) {
        val source = if (useSystemChooser) "系统分享选择器" else "标准图片分享"
        actionExecutor.execute {
            var prepared: PreparedImage? = null
            try {
                prepared = prepareValidatedUri(item, targetPkg, editorInfoPackage, source)
                val result = prepared
                mainHandler.post {
                    if (!actionExecutor.isShutdown && delivery.share(result, targetPkg, useSystemChooser)) {
                        notifySuccess(onSuccess)
                    }
                }
            } catch (e: Exception) {
                prepared?.diagnostic?.let {
                    it.commandException = exceptionText(e)
                    ImageSendDiagnostics.update(it)
                }
                TestLog.e(MODULE, "${source}准备异常: ${e.message}", e)
            }
        }
    }

    fun executeH1b(
        item: ImageItem,
        targetPkg: String,
        editorInfoPackage: String? = targetPkg,
        icProvider: () -> InputConnection?,
        isolatedTest: Boolean = false,
        onReport: ((String, Boolean) -> Unit)? = null,
        onSuccess: () -> Unit
    ) {
        actionExecutor.execute {
            var result: PreparedImage? = null
            try {
                result = prepareValidatedUri(item, targetPkg, editorInfoPackage,
                    if (isolatedTest) "自家 IME 悬浮窗实验" else "H1β", isolatedTest)
                val prepared = result
                val record = prepared.diagnostic
                record.branch = "H1β 直发"
                record.commandName = ImageDelivery.COMMAND
                record.bundleUriMatches = true
                ImageSendDiagnostics.update(record)
                mainHandler.post {
                    if (actionExecutor.isShutdown) return@post
                    val ic = try { icProvider() } catch (e: Exception) {
                        record.commandException = exceptionText(e)
                        ImageSendDiagnostics.update(record)
                        onReport?.invoke("发送取消：${e.message}", true)
                        return@post
                    }
                    record.inputConnection = if (ic == null) "NULL" else "正常"
                    if (ic == null) {
                        record.commandException = "InputConnection 为 null"
                        ImageSendDiagnostics.update(record)
                        TestLog.e(MODULE, "[${record.eventId}] [H1β] 失败: InputConnection 为 null")
                        onReport?.invoke("未递交命令：自家 IME 的 InputConnection 为 null", true)
                        if (!isolatedTest) launchFallbackShare(prepared, targetPkg, onSuccess)
                        return@post
                    }
                    val accepted = try {
                        val commandAccepted = delivery.commit(ic, prepared)
                        if (!isolatedTest && BuildConfig.DEBUG &&
                            DebugSendTestConfig.isSkipProviderDiagnosticAndCleanupEnabled(context)
                        ) {
                            TestLog.i(MODULE, "[${record.eventId}] DEBUG测试开关已开启，模拟 H1β 失败")
                            false
                        } else commandAccepted
                    } catch (e: Exception) {
                        record.commandException = exceptionText(e)
                        TestLog.e(MODULE, "[${record.eventId}] [H1β] 异常: ${e.message}", e)
                        null
                    }
                    record.commandResult = accepted
                    ImageSendDiagnostics.update(record)
                    TestLog.i(MODULE, "[${record.eventId}] performPrivateCommand accepted=$accepted isolated=$isolatedTest")
                    if (accepted == true) notifySuccess(onSuccess)
                    else if (!isolatedTest) launchFallbackShare(prepared, targetPkg, onSuccess)
                    if (isolatedTest) {
                        onReport?.invoke("原特化命令返回：${record.commandResult ?: record.commandException}\n等待 QQ 读取图片…", false)
                        mainHandler.postDelayed({
                            updateTimedCheck(record, true)
                            onReport?.invoke("事件：${record.eventId}\n原特化命令返回：${record.commandResult ?: record.commandException}\n" +
                                "外部读取：${record.providerOpen}\n请以 QQ 实际显示为准", true)
                        }, 5000)
                    } else {
                        scheduleDiagnostics(record)
                        if (accepted == true) scheduleFallback(prepared, targetPkg)
                    }
                }
            } catch (e: Exception) {
                result?.diagnostic?.let {
                    it.commandException = exceptionText(e)
                    ImageSendDiagnostics.update(it)
                }
                TestLog.e(MODULE, "[H1β] 准备异常: ${e.message}", e)
                mainHandler.post { onReport?.invoke("图片准备失败：${e.message}", true) }
            }
        }
    }

    fun executeE(
        item: ImageItem,
        targetPkg: String,
        editorInfoPackage: String? = targetPkg,
        icProvider: () -> InputConnection?,
        onSuccess: () -> Unit
    ) {
        actionExecutor.execute {
            var prepared: PreparedImage? = null
            try {
                prepared = prepareValidatedUri(item, targetPkg, editorInfoPackage, "剪贴板 E")
                val result = prepared
                val record = result.diagnostic
                record.branch = "剪贴板注入与标准粘贴"
                record.commandName = "performContextMenuAction(android.R.id.paste)"
                record.bundleUriMatches = true
                ImageSendDiagnostics.update(record)

                val restore = delivery.stageClipboard(result)
                mainHandler.post {
                    if (actionExecutor.isShutdown) return@post
                    delivery.paste(icProvider(), record)
                    scheduleDiagnostics(record)
                }
                mainHandler.postDelayed({ restore() }, 1000)
                // 保持原有行为：不论粘贴返回值如何，仍无条件回调成功。
                onSuccess()
            } catch (e: Exception) {
                prepared?.diagnostic?.let {
                    it.pasteException = exceptionText(e)
                    ImageSendDiagnostics.update(it)
                }
                TestLog.e(MODULE, "发送异常: ${e.message}", e)
            }
        }
    }

    /** Same image preparation as H1β; only the owner of the submitting input connection changes. */
    fun executeImeBridgeTest(
        item: ImageItem,
        targetPkg: String,
        validateSession: () -> Boolean,
        submit: (Uri, String, (Bundle) -> Unit) -> Unit,
        onReport: (String, Boolean) -> Unit
    ) {
        actionExecutor.execute {
            try {
                val prepared = prepareValidatedUri(item, targetPkg, null, "独立 IME 桥接实验")
                val record = prepared.diagnostic
                record.branch = "外部实验 IME + 原 H1β 命令（无兜底）"
                record.inputConnection = "org.suzu.imeprobe 持有；主应用不使用 IME 连接"
                record.commandName = ImageDelivery.COMMAND
                ImageSendDiagnostics.update(record)
                mainHandler.post {
                    try {
                        check(validateSession()) { "输入焦点或输入法已变化，取消提交" }
                        check(record.selfOpen == "SUCCESS" && record.grantCall == "SUCCESS") {
                            "图片准备或授权失败"
                        }
                        TestLog.i(MODULE, "[${record.eventId}] 桥接提交：target=$targetPkg uri=${prepared.uri} " +
                            "grant=${record.grantCall} permission=${record.permissionAfter}")
                        submit(prepared.uri, record.eventId) { reply ->
                            if (reply.getBoolean("ok")) {
                                record.commandResult = reply.getBoolean("accepted")
                            } else {
                                record.commandException = reply.getString("error") ?: "桥接无有效回执"
                            }
                            ImageSendDiagnostics.update(record)
                            onReport("命令回执：${record.commandResult ?: record.commandException}\n等待 QQ 读取记录…", false)
                            mainHandler.postDelayed({
                                updateTimedCheck(record, true)
                                val detail = "事件：${record.eventId}\n命令返回：${record.commandResult ?: record.commandException}\n" +
                                    "外部读取：${record.providerOpen}\n" +
                                    "请检查 QQ 的实际图片；返回 true 不代表发送成功。"
                                TestLog.i(MODULE, "[${record.eventId}] 桥接实验结果：$detail")
                                onReport(detail, true)
                            }, 5000)
                        }
                    } catch (e: Exception) {
                        record.commandException = exceptionText(e)
                        ImageSendDiagnostics.update(record)
                        onReport("桥接实验取消：${e.message}", true)
                    }
                }
            } catch (e: Exception) {
                TestLog.e(MODULE, "桥接图片准备失败", e)
                mainHandler.post { onReport("图片准备失败：${e.message}", true) }
            }
        }
    }

    /** Independent overlay experiment. Never obtains an IME connection or falls back to sharing. */
    fun executeOverlayPasteTest(
        item: ImageItem,
        targetPkg: String,
        validateSession: () -> Boolean,
        paste: () -> Boolean,
        onReport: (String, Boolean) -> Unit
    ) {
        actionExecutor.execute {
            try {
                val prepared = prepareValidatedUri(item, targetPkg, null, "独立悬浮窗实验")
                val record = prepared.diagnostic
                record.branch = "非 IME：剪贴板 URI + 无障碍粘贴（无分享兜底）"
                record.inputConnection = "未使用（不是 IME 私有命令测试）"
                record.commandName = "AccessibilityNodeInfo.ACTION_PASTE"
                mainHandler.post {
                    try {
                        check(validateSession()) { "输入焦点或输入法已变化，已取消" }
                        check(record.selfOpen == "SUCCESS" && record.grantCall == "SUCCESS") {
                            "图片准备或 URI 授权失败"
                        }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        try {
                            clipboard.setPrimaryClip(ClipData(
                                ClipDescription("suzu_overlay_test", arrayOf(prepared.mimeType)),
                                ClipData.Item(prepared.uri)
                            ))
                        } catch (e: Exception) {
                            record.clipboardSetException = exceptionText(e)
                            throw e
                        }
                        check(validateSession()) { "输入会话已变化，已取消粘贴" }
                        record.pasteResult = paste()
                        ImageSendDiagnostics.update(record)
                        onReport("粘贴动作返回 ${record.pasteResult}；等待图片读取记录…", false)
                        mainHandler.postDelayed({
                            updateTimedCheck(record, true)
                            onReport(
                                "粘贴返回 ${record.pasteResult}\nProvider 读取：${record.providerOpen}\n" +
                                    "请以聊天内实际图片为准；返回 true 不代表发送成功。",
                                true
                            )
                        }, 5000L)
                    } catch (e: Exception) {
                        record.pasteException = exceptionText(e)
                        ImageSendDiagnostics.update(record)
                        onReport("测试未完成：${e.message}", true)
                    }
                }
            } catch (e: Exception) {
                TestLog.e(MODULE, "独立悬浮窗图片准备失败", e)
                mainHandler.post { onReport("图片准备失败：${e.message}", true) }
            }
        }
    }

    // A usage callback failure is not a failed delivery and must never trigger another send.
    private fun notifySuccess(onSuccess: () -> Unit) {
        try { onSuccess() }
        catch (e: Exception) { TestLog.e(MODULE, "发送后回调异常", e) }
    }

    private fun launchFallbackShare(prepared: PreparedImage, targetPkg: String, onSuccess: () -> Unit) {
        if (actionExecutor.isShutdown || !KeyboardConfig.isSendFailureForwardEnabled(context)) return
        if (delivery.share(prepared, targetPkg, useSystemChooser = false)) notifySuccess(onSuccess)
    }

    private fun prepareValidatedUri(
        item: ImageItem,
        targetPkg: String,
        editorInfoPackage: String?,
        source: String,
        isolatedExperiment: Boolean = false,
        forceGif: Boolean = false
    ): PreparedImage {
        val sendDir = File(context.cacheDir, if (isolatedExperiment) "send/overlay-work" else "send")
            .apply { if (!exists()) mkdirs() }
        val placeholder = File(sendDir, "pending_${System.currentTimeMillis()}.tmp")
        val record = ImageSendDiagnostics.newRecord(editorInfoPackage, targetPkg, item, source, placeholder)
        record.isolatedExperiment = isolatedExperiment
        record.inputConnection = "未检查"
        ImageSendDiagnostics.add(record)

        val sp = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        // 默认值必须与 SettingsOtherActivity.DEFAULT_CONVERT_PNG_TO_GIF 保持 true，
        // 保证新用户未手动改动设置时，本页开关显示与实际发送行为一致。
        val convertEnabled = forceGif || sp.getBoolean("convert_png_to_gif_on_send", true)
        val isOriginalGif = item.mimeType == "image/gif" ||
            (item is ImageItem.SuzuResource && item.format.equals("gif", ignoreCase = true))
        var actualFile: File? = null
        TestLog.i(MODULE, "[${record.eventId}] GIF preparation: enabled=$convertEnabled, originalGif=$isOriginalGif")

        if (convertEnabled && !isOriginalGif && item is ImageItem.SuzuResource) {
            actualFile = StaticSendCache.prepare(item.file, StaticSendCache.directory(context)) { gif, md5 ->
                StaticSendCache.recordIdentity(context, item.file, gif, md5)
            }
        } else if (convertEnabled && !isOriginalGif) {
            val deterministicKey = when (item) {
                is ImageItem.SuzuResource -> item.file.name.substringBeforeLast(".")
                is ImageItem.AssetSample -> "asset_${item.assetFileName.substringBeforeLast(".")}"
                is ImageItem.MediaStoreImage -> "media_${item.id}_${item.dateModified}"
            }
            val cachedGifFile = File(sendDir, "png2gif_v2_${deterministicKey}.gif")
            if (PngToGifConverter.isValidGif(cachedGifFile)) {
                cachedGifFile.setLastModified(System.currentTimeMillis())
                actualFile = cachedGifFile
            } else {
                if (cachedGifFile.exists()) cachedGifFile.delete()
                val inputStreamProvider: () -> java.io.InputStream? = {
                    when (item) {
                        is ImageItem.AssetSample -> context.assets.open(item.assetFileName)
                        is ImageItem.MediaStoreImage -> context.contentResolver.openInputStream(item.uri)
                        is ImageItem.SuzuResource -> item.file.inputStream()
                    }
                }
                if (PngToGifConverter.convertPngToGif(inputStreamProvider, cachedGifFile) &&
                    PngToGifConverter.isValidGif(cachedGifFile)
                ) actualFile = cachedGifFile
            }
        }

        if (convertEnabled && !isOriginalGif && actualFile == null) {
            if (forceGif) error("静态图转 GIF 失败，本次未提交微信命令；请换小于 100 万像素的图片或原生 GIF")
            TestLog.w(MODULE, "[${record.eventId}] GIF 转换失败，回退发送原图: ${item.displayName}")
        }
        val finalFile: File
        val isCachedGif: Boolean
        val deleteFileOnCleanup: Boolean
        if (actualFile != null) {
            finalFile = actualFile
            isCachedGif = true
            // Library conversion caches also prove exact send/reimport matches.
            // The library maintenance pass removes conversions with no remaining source.
            deleteFileOnCleanup = item !is ImageItem.SuzuResource
        } else if (item is ImageItem.SuzuResource) {
            // 资源库文件已经位于 filesDir/resources/，直接通过 FileProvider 授权读取，
            // 不再复制到 cache/send；源文件严禁交给发送清理逻辑删除。
            finalFile = item.file
            isCachedGif = false
            deleteFileOnCleanup = false
        } else {
            isCachedGif = false
            deleteFileOnCleanup = true
            val ext = if (isOriginalGif) ".gif" else ".png"
            val safeName = if (item.displayName.contains(".")) item.displayName else "${item.displayName}$ext"
            finalFile = File(sendDir, "send_${System.currentTimeMillis()}_$safeName")
            when (item) {
                is ImageItem.AssetSample -> context.assets.open(item.assetFileName).use { input ->
                    FileOutputStream(finalFile).use { input.copyTo(it) }
                }
                is ImageItem.MediaStoreImage -> context.contentResolver.openInputStream(item.uri)?.use { input ->
                    FileOutputStream(finalFile).use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("无法打开图库输入流: ${item.uri}")
                is ImageItem.SuzuResource -> error("SuzuResource 不应进入发送副本分支")
            }
        }

        val grantedFile = if (isolatedExperiment) {
            SendSnapshot.create(finalFile, File(context.cacheDir, "send/overlay-attempts"))
        } else finalFile
        val cleanupGrantedFile = isolatedExperiment || deleteFileOnCleanup
        record.filePath = grantedFile.absolutePath
        record.fileExists = grantedFile.exists()
        record.fileLength = grantedFile.length()
        record.fileExtension = grantedFile.extension
        record.detectedMime = if (isCachedGif || isOriginalGif) "image/gif" else "image/png"

        val uri = FileProvider.getUriForFile(context, BuildConfig.FILE_PROVIDER_AUTHORITY, grantedFile)
        record.uri = uri.toString()
        record.authority = uri.authority.orEmpty()
        ImageSendDiagnostics.associate(uri, record.eventId)

        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                record.selfStatSize = pfd.statSize
                record.selfOpen = "SUCCESS"
            }
            record.providerMimeType = context.contentResolver.getType(uri)
        } catch (e: Exception) {
            record.selfOpen = "FAILED"
            record.selfExceptionType = e::class.java.name
            record.selfExceptionMessage = e.message
            record.selfStack = android.util.Log.getStackTraceString(e)
            TestLog.e(MODULE, "[$record.eventId] SELF_URI_READ_FAILED", e)
        }
        queryUidAndGrant(record, uri, targetPkg, grantedFile, cleanupGrantedFile)
        return PreparedImage(uri, grantedFile, record.detectedMime, record, cleanupGrantedFile)
    }

    private fun queryUidAndGrant(
        record: ImageSendDiagnostics.Record,
        uri: Uri,
        targetPkg: String,
        file: File,
        deleteFileOnCleanup: Boolean
    ) {
        try {
            record.targetUid = if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageUid(targetPkg, android.content.pm.PackageManager.PackageInfoFlags.of(0))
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
        record.permissionBefore = checkPermission(uri, record.targetUid)
        try {
            context.grantUriPermission(targetPkg, uri, READ_FLAG)
            record.grantCall = "SUCCESS"
            normalGrantTracker[uri] = ActiveGrant(uri, targetPkg, file, System.currentTimeMillis(), record.eventId)
            scheduleNormalGrantCleanup(uri, 60000L, deleteFileOnCleanup)
        } catch (e: Exception) {
            record.grantCall = "FAILED"
            record.grantException = exceptionText(e)
        }
        record.permissionAfter = checkPermission(uri, record.targetUid)
        ImageSendDiagnostics.update(record)
    }

    private fun checkPermission(uri: Uri, uid: Int?): String {
        if (uid == null) return "UNKNOWN"
        return when (context.checkUriPermission(uri, -1, uid, READ_FLAG)) {
            PackageManager.PERMISSION_GRANTED -> "GRANTED"
            PackageManager.PERMISSION_DENIED -> "DENIED"
            else -> "UNKNOWN"
        }
    }

    private fun scheduleDiagnostics(record: ImageSendDiagnostics.Record) {
        mainHandler.postDelayed({ updateTimedCheck(record, false) }, 1000L)
        mainHandler.postDelayed({ updateTimedCheck(record, true) }, 5000L)
    }

    // Both checks run on the main thread. The original command already counted as usage.
    private fun scheduleFallback(image: PreparedImage, targetPkg: String) {
        var attempted = false
        val record = image.diagnostic
        fun checkRead() {
            if (attempted || actionExecutor.isShutdown || record.providerOpen != "未发生" ||
                record.revokeOrDelete.isNotBlank() || !KeyboardConfig.isSendFailureForwardEnabled(context)) return
            attempted = true
            TestLog.w(MODULE, "[${record.eventId}] 未检测到 Provider openFile，自动转入通道B")
            delivery.share(image, targetPkg, useSystemChooser = false)
        }
        mainHandler.postDelayed({ checkRead() }, FALLBACK_CHECK_DELAY_MS)
        mainHandler.postDelayed({ checkRead() }, 5000L)
    }

    private fun updateTimedCheck(record: ImageSendDiagnostics.Record, fiveSeconds: Boolean) {
        val state = checkPermission(Uri.parse(record.uri), record.targetUid)
        val file = File(record.filePath)
        if (fiveSeconds) {
            record.permissionAfter5s = state
            record.fileExistsAfter5s = file.exists()
            record.fileLengthAfter5s = file.length()
        } else {
            record.permissionAfter1s = state
            record.fileExistsAfter1s = file.exists()
            record.fileLengthAfter1s = file.length()
        }
        ImageSendDiagnostics.update(record)
    }

    private fun scheduleNormalGrantCleanup(uri: Uri, delayMs: Long, deleteFileOnCleanup: Boolean) {
        if (grantForUri(uri)?.isolatedExperiment != true && grantForUri(uri)?.source != "独立 IME 桥接实验" && BuildConfig.DEBUG &&
            DebugSendTestConfig.isSkipProviderDiagnosticAndCleanupEnabled(context)
        ) {
            TestLog.i(MODULE, "[$uri] DEBUG测试开关已开启，跳过撤销授权及临时文件清理")
            return
        }
        mainHandler.postDelayed({
            val grant = normalGrantTracker.remove(uri) ?: return@postDelayed
            val beforeExists = grant.file.exists()
            val beforeLength = grant.file.length()
            try {
                grant.targetPkg?.let { context.revokeUriPermission(grant.uri, READ_FLAG) }
                ImageSendDiagnostics.recordCleanup(
                    eventId = grant.eventId,
                    uri = grant.uri,
                    file = grant.file,
                    reason = "60秒定时清理：revokeUriPermission",
                    beforeExists = beforeExists,
                    beforeLength = beforeLength,
                    result = "REVOKE_SUCCESS"
                )
                if (deleteFileOnCleanup && grant.file.exists()) {
                    val deleteBeforeExists = grant.file.exists()
                    val deleteBeforeLength = grant.file.length()
                    val deleted = grant.file.delete()
                    ImageSendDiagnostics.recordCleanup(
                        eventId = grant.eventId,
                        uri = grant.uri,
                        file = grant.file,
                        reason = "60秒定时清理：临时文件 delete()",
                        beforeExists = deleteBeforeExists,
                        beforeLength = deleteBeforeLength,
                        result = if (deleted) "DELETE_SUCCESS" else "DELETE_FAILED"
                    )
                }
            } catch (e: Exception) {
                val record = grantForUri(grant.uri)
                if (record != null) {
                    record.revokeOrDelete =
                        "${record.revokeOrDelete}\n" +
                            "eventId=${grant.eventId}, uri=${grant.uri}, filePath=${grant.file.absolutePath}, " +
                            "time=${System.currentTimeMillis()}, reason=60秒定时清理异常, " +
                            "exception=${exceptionText(e)}"
                    ImageSendDiagnostics.update(record)
                }
            }
        }, delayMs)
    }

    private fun grantForUri(uri: Uri): ImageSendDiagnostics.Record? =
        ImageSendDiagnostics.recordForUri(uri)

    fun destroy() {
        actionExecutor.shutdown()
    }
}
