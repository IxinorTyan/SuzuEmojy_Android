package com.suzu.test.ime.sender

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import androidx.core.content.FileProvider
import com.suzu.test.BuildConfig
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.TestImageIME
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.log.TestLog
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Prewarm on input start; recheck encrypted token candidates before cross-session reuse. */
internal class WeChatImageSender(private val ime: TestImageIME, private val imageSender: ImageSender,
    private val onSent: (ImageItem) -> Unit) {
    private class SendJob(val session: Long, item: ImageItem?, val pfd: Boolean,
        val trace: ImageSendDiagnostics.Record) {
        val flow = WeChatTokenFlow(session)
        val image = WeChatQueuedImage(session, item)
        var credential: WeChatTokenCredential? = null
        var imageSubmitted = false
        var usageRecorded = false
        var preparedItem: ImageItem? = null
        var candidates: Iterator<WeChatTokenCredential> = emptyList<WeChatTokenCredential>().iterator()
        val startedAt = SystemClock.elapsedRealtime()
    }
    private class Pending(val action: String, val session: Long, val record: ImageSendDiagnostics.Record,
        val descriptor: ParcelFileDescriptor?, val job: SendJob?, val withToken: Boolean) {
        var completed = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val cleanupHandler = Handler(Looper.getMainLooper())
    private val pending = mutableMapOf<String, Pending>()
    private val identity = WeChatIdentitySession()
    private val tokenClient = WeChatTokenClient(ime)
    private val tokenCache = WeChatTokenCache(ime)
    private var cacheLoaded = false
    private var active: SendJob? = null
    private var cachedCredential: WeChatTokenCredential? = null
    private var cachedSession: Long? = null
    private var currentSession: Long? = null
    private var latestCommandId: String? = null
    private var destroyed = false
    private var tokenStage = "尚未申请动态令牌"
    private var verifyCode: Long? = null
    private val receiverVersion = try {
        @Suppress("DEPRECATION")
        val info = ime.packageManager.getPackageInfo(WeChatProbeProtocol.TARGET, 0)
        @Suppress("DEPRECATION")
        info.versionName to if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) { null to -1L }
    var onChanged: () -> Unit = {}
    var usePfd = false
    var status = "进入微信时提前认证；本地令牌经微信复核后复用，不自动转搜狗。"
        private set

    init {
        tokenCache.load {
            cacheLoaded = true
            if (!destroyed) active?.takeIf { isCurrent(it.session) && it.flow.stage == WeChatTokenFlow.Stage.READY }
                ?.let(::beginAuthentication)
        }
    }

    private fun report(text: String) {
        status = text
        TestLog.i("WeChatProbe", text)
        onChanged()
    }

    private fun clearSession() {
        active?.flow?.cancel()
        active?.image?.cancel()
        active?.credential = null
        active = null
        tokenClient.cancel()
        cachedCredential = null
        cachedSession = null
        verifyCode = null
        tokenStage = "当前会话尚未申请动态令牌"
        identity.clear()
    }

    fun onInputStarted(session: Long, packageName: String?) {
        if (currentSession != session || packageName != WeChatProbeProtocol.TARGET) {
            clearSession()
            status = "正在提前准备微信认证；未选择图片时不会发送任何消息。"
        }
        currentSession = session
        identity.start(session, packageName)
        onChanged()
        if (packageName == WeChatProbeProtocol.TARGET) handler.post {
            if (isCurrent(session) && active == null) {
                val job = SendJob(session, null, usePfd, newRecord("auth_prewarm"))
                active = job
                if (cacheLoaded) beginAuthentication(job)
            }
        }
    }

    fun onInputFinished() {
        clearSession()
        currentSession = null
        onChanged()
    }

    private fun isCurrent(session: Long) = !destroyed && ime.inputSessionVersion == session &&
        ime.currentInputStarted && ime.currentInputEditorInfo?.packageName == WeChatProbeProtocol.TARGET

    fun currentIdentifier(): String? = if (isCurrent(ime.inputSessionVersion))
        identity.readIdentifier(ime.inputSessionVersion) else null

    fun capabilities(): String {
        val info = ime.currentInputEditorInfo
        val extras = info?.extras
        return "目标=${info?.packageName} session=${ime.inputSessionVersion}\n" +
            "wechat_scene=${extras?.getInt("wechat_scene")} if_support_new_wxkb=${extras?.getBoolean("if_support_new_wxkb")}\n" +
            "wechat_support_ability=${extras?.getLong("wechat_support_ability")}\n" +
            "if_support_file_ability=${extras?.getLong("if_support_file_ability")} " +
            "if_support_identity_ability=${extras?.getLong("if_support_identity_ability")}"
    }

    fun reportText(): String = buildString {
        appendLine("Suzu 微信令牌缓存实验 v9 / ${BuildConfig.VERSION_NAME}")
        appendLine("实验包=${BuildConfig.APPLICATION_ID}")
        appendLine("Provider=${BuildConfig.FILE_PROVIDER_AUTHORITY}")
        appendLine("微信版本=${receiverVersion.first ?: "未读取到"} / ${receiverVersion.second}（仅诊断，不限制小版本）")
        appendLine("设备 ABI=${Build.SUPPORTED_ABIS.joinToString()}；原生运行时=WeType 4.0.2 ARM64")
        appendLine("原生业务版本=${WeChatNativeClientVersion.wireVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)}（Suzu 自身四段数字版本）")
        appendLine(status)
        appendLine(identity.summary())
        appendLine("原生签发阶段：$tokenStage")
        appendLine("verify_identity_token 回执=${verifyCode ?: "当前会话尚无有效回执"}")
        val cached = cachedSession == ime.inputSessionVersion &&
            cachedCredential?.validAt(SystemClock.elapsedRealtime()) == true
        appendLine("当前会话已验证令牌缓存=$cached（不输出令牌、UIN 原文）")
        appendLine("本地有效令牌候选=${tokenCache.candidates().size}/4；Keystore 加密，不备份；跨会话先 check_identity_token")
        appendLine("当前令牌剩余有效期秒=${cachedCredential?.let { ((it.expiresAt - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0) } ?: "无"}")
        appendLine("预认证期间最多接收一张待发图片；输入会话结束即取消，不向新聊天补发。")
        appendLine("活动阶段=${active?.flow?.stage ?: "无"}；只在验证 0 且未过期时向图片命令写入 i_t")
        appendLine("当前输入会话：")
        appendLine(capabilities())
        appendLine("微信不自动转搜狗、分享或粘贴；QQ/TIM 走搜狗，其他应用默认粘贴。")
        for (record in ImageSendDiagnostics.recent().filter { it.isolatedExperiment }) {
            appendLine()
            appendLine("事件 ID：${record.eventId}，时间：${record.timestamp}")
            appendLine("命令：${record.commandName}，目标：${record.targetPackage}")
            appendLine(record.protocolDetails)
            appendLine("命令递交返回：${record.commandResult ?: "未执行/非私有命令阶段"}（不是业务成功结果）")
            if (record.uri.isNotEmpty()) {
                appendLine("文件：${record.fileExtension}，${record.fileLength} B，存在=${record.fileExists}")
                appendLine("Provider openFile：${record.providerOpen}")
                if (record.providerReader.isNotBlank()) appendLine("读取者：${record.providerReader}")
            }
            appendLine("结果：${record.commandReply}")
            if (record.commandException != null) appendLine("命令异常：${record.commandException}")
        }
    }

    private fun newRecord(action: String, file: File = File(ime.cacheDir, "identity-no-file")) =
        ImageSendDiagnostics.newRecord(WeChatProbeProtocol.TARGET, WeChatProbeProtocol.TARGET,
            file, "微信动态令牌", file).apply {
            isolatedExperiment = BuildConfig.WECHAT_SEND_EXPERIMENT
            inputConnection = "正常"
            branch = "微信动态令牌，无搜狗/分享/粘贴兜底"
            commandName = action
            protocolDetails = capabilities()
            ImageSendDiagnostics.add(this)
        }

    private fun available(forImage: Boolean = false): Boolean {
        if (!isCurrent(ime.inputSessionVersion)) {
            report("请在微信专用测试聊天的输入框使用实验输入法。")
            return false
        }
        if (active?.flow?.terminal() == false) {
            if (forImage && active!!.image.empty() && active!!.flow.stage in listOf(
                    WeChatTokenFlow.Stage.READY, WeChatTokenFlow.Stage.CHECKING, WeChatTokenFlow.Stage.IDENTITY,
                    WeChatTokenFlow.Stage.ISSUING, WeChatTokenFlow.Stage.VERIFYING, WeChatTokenFlow.Stage.PREPARING)) return true
            report("当前请求仍在 ${active!!.flow.stage} 阶段；先等待结果。若发送结果不明，请检查聊天后重新进入输入会话。")
            return false
        }
        return true
    }

    fun sendSample() {
        if (!available(forImage = true)) return
        val dir = File(ime.cacheDir, "send/wechat-probe").apply { mkdirs() }
        val file = File(dir, "suzu-wechat-test.png")
        val bitmap = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).apply {
            drawColor(android.graphics.Color.rgb(255, 214, 104))
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                textSize = 34f
                textAlign = android.graphics.Paint.Align.CENTER
            }
            drawText("Suzu", 80f, 77f, paint)
            paint.textSize = 22f
            drawText("WX TEST", 80f, 111f, paint)
        }
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        send(ImageItem.SuzuResource(-1, file, "png", false, file.name, "image/png"))
    }

    fun send(item: ImageItem) {
        if (!available(forImage = true)) return
        val session = ime.inputSessionVersion
        val warming = active?.takeIf { !it.flow.terminal() && it.image.empty() }
        if (warming != null) {
            if (warming.flow.stage == WeChatTokenFlow.Stage.PREPARING &&
                warming.credential?.validAt(SystemClock.elapsedRealtime()) != true) {
                warming.flow.cancel()
                warming.image.cancel()
            } else {
                check(warming.image.offer(session, item))
                warming.trace.protocolDetails += "\n用户选择了一张图片；仅绑定当前 session=$session 的预认证，不追加第二张。"
                ImageSendDiagnostics.update(warming.trace)
                if (warming.flow.stage == WeChatTokenFlow.Stage.PREPARING) prepareImage(warming)
                else report("图片已排入当前会话，正在完成预认证；不用重复点击。")
                return
            }
        }
        val job = SendJob(session, item, usePfd, newRecord("dynamic_token_flow"))
        active = job
        val cached = cachedCredential?.takeIf { cachedSession == session && it.validAt(SystemClock.elapsedRealtime()) }
        if (cached != null) {
            job.credential = cached
            job.flow.useCachedCredential()
            job.trace.protocolDetails += "\n复用当前会话经微信验证且未过期的令牌；不刷新临时标识。"
            prepareImage(job)
            return
        }
        cachedCredential = null
        cachedSession = null
        verifyCode = null
        if (cacheLoaded) beginAuthentication(job)
        else report("正在载入本地认证缓存；图片仅保留在当前会话。")
    }

    private fun beginAuthentication(job: SendJob) {
        if (active !== job || !isCurrent(job.session) || job.flow.stage != WeChatTokenFlow.Stage.READY) return
        val extras = ime.currentInputEditorInfo?.extras
        if (!WeChatProbeProtocol.supportsIdentityPreflight(
                extras?.getBoolean("if_support_new_wxkb") == true, extras?.getLong("if_support_identity_ability") ?: 0)) {
            fail(job, "当前输入框未声明身份协议能力；未请求后台、未提交图片")
            return
        }
        job.candidates = tokenCache.candidates().iterator()
        checkNextCandidate(job)
    }

    private fun checkNextCandidate(job: SendJob) {
        if (active !== job || !isCurrent(job.session) || job.flow.stage != WeChatTokenFlow.Stage.READY) return
        while (job.candidates.hasNext()) {
            val candidate = job.candidates.next()
            if (!candidate.validAt(SystemClock.elapsedRealtime())) continue
            job.credential = candidate
            val id = System.nanoTime().toString()
            job.flow.beginCacheCheck(id)
            tokenStage = "正在让微信复核本地令牌；不刷新临时标识、不请求签发"
            val record = newRecord(WeChatProbeProtocol.CHECK_IDENTITY_TOKEN)
            record.protocolDetails += "\n链路事件=${job.trace.eventId}；str=加密缓存候选（不输出原文）；不携带图片。"
            submit(WeChatProbeProtocol.CHECK_IDENTITY_TOKEN, job.session, record, job = job, credential = candidate, commandId = id)
            return
        }
        job.credential = null
        beginFreshIdentity(job)
    }

    private fun beginFreshIdentity(job: SendJob) {
        val id = System.nanoTime().toString()
        job.flow.beginIdentity(id)
        val record = newRecord(WeChatProbeProtocol.VERIFY_IDENTITY)
        record.protocolDetails += "\n用途=动态令牌所需临时标识；链路事件=${job.trace.eventId}；不传图片。"
        submit(WeChatProbeProtocol.VERIFY_IDENTITY, job.session, record, job = job, commandId = id)
    }

    private fun authenticationReady(job: SendJob, reused: Boolean) {
        val credential = requireNotNull(job.credential)
        if (!credential.validAt(SystemClock.elapsedRealtime())) { fail(job, "认证完成时令牌已过期"); return }
        cachedCredential = credential
        cachedSession = job.session
        tokenCache.remember(credential)
        tokenStage = if (reused) "缓存复核 code=0；未获取标识、未重新签发" else "动态签发完成且微信令牌验证 code=0"
        val elapsed = SystemClock.elapsedRealtime() - job.startedAt
        job.trace.protocolDetails += "\n$tokenStage；认证耗时=${elapsed}ms；待发图片=${!job.image.empty()}"
        ImageSendDiagnostics.update(job.trace)
        if (job.image.empty()) report("认证已提前完成（${elapsed}ms）；选择图片即可发送。$tokenStage")
        else prepareImage(job)
    }

    private fun issue(job: SendJob, id: String, identifier: String) {
        tokenStage = "开始原生初始化/签发"
        job.trace.protocolDetails += "\n取得非空临时标识 length=${identifier.length}；申请自己的 UIN/动态令牌。"
        ImageSendDiagnostics.update(job.trace)
        report("正在申请动态令牌；本阶段未提交图片，不会转搜狗。")
        tokenClient.request(id, identifier, { progress ->
            if (active === job && isCurrent(job.session) && job.flow.stage == WeChatTokenFlow.Stage.ISSUING) {
                tokenStage = progress
                job.trace.protocolDetails += "\n原生阶段：$progress"
                ImageSendDiagnostics.update(job.trace)
                report(progress)
            }
        }, { credential, error ->
            if (active !== job || !isCurrent(job.session) || job.flow.stage != WeChatTokenFlow.Stage.ISSUING) return@request
            if (credential == null) {
                tokenStage = error ?: "签发失败"
                fail(job, tokenStage)
            } else {
                job.credential = credential
                tokenStage = "收到非空动态令牌，length=${credential.token.length}；尚待微信验证"
                job.trace.protocolDetails += "\n$tokenStage"
                val commandId = System.nanoTime().toString()
                if (job.flow.beginVerification(job.session, commandId)) {
                    val record = newRecord(WeChatProbeProtocol.VERIFY_IDENTITY_TOKEN)
                    record.protocolDetails += "\n链路事件=${job.trace.eventId}；wt_id=本实验独立 UIN；str=动态签发令牌（不输出原文）。"
                    submit(WeChatProbeProtocol.VERIFY_IDENTITY_TOKEN, job.session, record,
                        job = job, credential = credential, commandId = commandId)
                }
            }
        })
    }

    private fun prepareImage(job: SendJob) {
        if (!isCurrent(job.session) || active !== job) { job.flow.cancel(); return }
        val item = job.image.beginPreparing(ime.inputSessionVersion) ?: return
        job.preparedItem = item
        val credential = job.credential
        if (credential?.validAt(SystemClock.elapsedRealtime()) != true) {
            fail(job, "令牌已过期或缺失；未提交图片")
            return
        }
        report("微信令牌验证通过，正在准备 GIF；尚未提交图片。")
        // Authenticate first so the 60-second file grant does not expire during network initialization.
        imageSender.prepareWechatImage(item, { uri, file, record ->
            if (active !== job || !isCurrent(job.session) || job.flow.stage != WeChatTokenFlow.Stage.PREPARING) return@prepareWechatImage
            if (!credential.validAt(SystemClock.elapsedRealtime())) { fail(job, "图片准备完成时令牌已过期；未发送"); return@prepareWechatImage }
            val id = System.nanoTime().toString()
            if (job.flow.beginSend(id)) {
                record.protocolDetails = capabilities() + "\n链路事件=${job.trace.eventId}；只走已验证动态令牌的新协议。"
                submit(WeChatProbeProtocol.SEND_EMOJI, job.session, record, job.pfd, uri, file,
                    job = job, credential = credential, commandId = id)
            }
        }, { error ->
            if (active === job && isCurrent(job.session)) fail(job, "图片准备失败：${error.javaClass.simpleName}")
        })
    }

    private fun fail(job: SendJob, reason: String) {
        if (active !== job || !isCurrent(job.session)) { job.flow.cancel(); job.credential = null; return }
        if (job.flow.stage == WeChatTokenFlow.Stage.SENT) return
        val hadImage = !job.image.empty()
        job.flow.fail()
        job.image.cancel()
        job.credential = null
        cachedCredential = null
        cachedSession = null
        tokenClient.cancel()
        val suffix = if (job.imageSubmitted) "图片命令已递交，请检查聊天；未重发或转搜狗。" else "未提交图片，未转搜狗。"
        job.trace.commandReply = "$reason；$suffix"
        ImageSendDiagnostics.update(job.trace)
        report(job.trace.commandReply)
        if (!BuildConfig.WECHAT_SEND_EXPERIMENT && hadImage) {
            android.widget.Toast.makeText(ime, job.trace.commandReply, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun verifyIdentity() {
        if (!available(forImage = true)) return
        active?.flow?.cancel()
        active?.image?.cancel()
        active = null
        tokenClient.cancel()
        cachedCredential = null
        cachedSession = null
        tokenCache.clear()
        verifyCode = null
        active?.credential = null
        tokenStage = "手动刷新临时标识；已清除当前及本地令牌缓存，测试图将重新签发"
        submit(WeChatProbeProtocol.VERIFY_IDENTITY, ime.inputSessionVersion, newRecord(WeChatProbeProtocol.VERIFY_IDENTITY))
    }

    fun verifyFile() {
        if (!isCurrent(ime.inputSessionVersion)) { report("请先打开微信聊天输入框。"); return }
        val dir = File(ime.cacheDir, "send/wechat-probe").apply { mkdirs() }
        val file = File.createTempFile("verify_", ".txt", dir)
        val bytes = UUID.randomUUID().toString().replace("-", "").take(16).toByteArray(Charsets.UTF_8)
        file.outputStream().use { it.write(bytes) }
        val record = newRecord(WeChatProbeProtocol.VERIFY_FILE, file)
        val uri = FileProvider.getUriForFile(ime, BuildConfig.FILE_PROVIDER_AUTHORITY, file)
        record.uri = uri.toString()
        record.authority = uri.authority.orEmpty()
        ImageSendDiagnostics.associate(uri, record.eventId)
        ime.grantUriPermission(WeChatProbeProtocol.TARGET, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        record.grantCall = "SUCCESS"
        val digest = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        submit(WeChatProbeProtocol.VERIFY_FILE, ime.inputSessionVersion, record, usePfd, uri, file, digest)
        val context = ime.applicationContext
        cleanupHandler.postDelayed({
            context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            file.delete()
        }, 60_000)
    }

    private fun submit(action: String, session: Long, record: ImageSendDiagnostics.Record,
        pfd: Boolean = false, uri: Uri? = null, file: File? = null, digest: String? = null,
        job: SendJob? = null, credential: WeChatTokenCredential? = null,
        commandId: String = System.nanoTime().toString()) {
        val ic = ime.currentInputConnection
        if (!isCurrent(session) || ic == null) {
            record.commandException = "输入连接或会话已结束，未提交"
            ImageSendDiagnostics.update(record)
            job?.flow?.cancel()
            return
        }
        if (action == WeChatProbeProtocol.VERIFY_IDENTITY) identity.begin(session, commandId)
        var descriptor: ParcelFileDescriptor? = null
        var attempted = false
        try {
            val request = Bundle().apply {
                putString("command_id", commandId)
                putLong("perform_timestamp", SystemClock.elapsedRealtime())
                putBoolean("f_t_f_pfd", pfd)
                if (file != null) {
                    val key = WeChatProbeProtocol.fileKey(action, pfd)
                    if (pfd) {
                        descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        putParcelable(key, descriptor)
                    } else putString(key, requireNotNull(uri).toString())
                }
                if (action == WeChatProbeProtocol.VERIFY_IDENTITY_TOKEN) {
                    val verifiedInput = requireNotNull(credential)
                    require(verifiedInput.validAt(SystemClock.elapsedRealtime()))
                    putString("wt_id", verifiedInput.ownUin)
                    putString("str", verifiedInput.token)
                }
                if (action == WeChatProbeProtocol.CHECK_IDENTITY_TOKEN) {
                    putString("str", requireNotNull(credential).token)
                }
                if (action == WeChatProbeProtocol.SEND_EMOJI) {
                    val verifiedInput = requireNotNull(credential)
                    require(verifiedInput.validAt(SystemClock.elapsedRealtime()))
                    putString("i_t", verifiedInput.token)
                    putString("activity_id", null)
                    putString("product_id", null)
                    putString("designer_id", null)
                }
                if (action == WeChatProbeProtocol.VERIFY_FILE) {
                    putInt("verify_ability", if (pfd) 2 else 1)
                    putString("content", digest)
                }
            }
            val withToken = action == WeChatProbeProtocol.SEND_EMOJI
            record.commandName = action
            record.bundleUriMatches = !pfd && uri != null
            record.protocolDetails += "\n请求 session=$session command_id=$commandId；f_t_f_pfd=$pfd；携带 i_t=$withToken"
            if (file != null) record.protocolDetails += "\n文件通道=${if (pfd) "PFD（不经过 Provider）" else "URI"}"
            record.commandReply = "等待回执；返回 true 不是业务成功"
            latestCommandId = commandId
            pending[commandId] = Pending(action, session, record, descriptor, job, withToken)
            attempted = true
            if (action == WeChatProbeProtocol.SEND_EMOJI) job!!.imageSubmitted = true
            record.commandResult = ic.performPrivateCommand(action, request)
            ImageSendDiagnostics.update(record)
            if (record.commandResult == false) unavailable(action, commandId, pending.getValue(commandId), "递交返回 false")
            else if (latestCommandId == commandId && !pending.getValue(commandId).completed) report("$action 已递交，等待微信回执。")
            val timeout = when (action) {
                WeChatProbeProtocol.VERIFY_IDENTITY_TOKEN -> 30_000L
                WeChatProbeProtocol.SEND_EMOJI -> 10_000L
                else -> 5_000L
            }
            handler.postDelayed({
                val waiting = pending[commandId]
                if (waiting != null && !waiting.completed) unavailable(action, commandId, waiting, "等待回执超时")
            }, timeout)
        } catch (error: Exception) {
            record.commandException = "${error.javaClass.simpleName}（不输出请求内容）"
            ImageSendDiagnostics.update(record)
            if (!attempted) {
                descriptor?.close()
                if (job != null) fail(job, "$action 构造/文件准备失败：${error.javaClass.simpleName}")
            } else pending[commandId]?.let { unavailable(action, commandId, it, "递交异常：${error.javaClass.simpleName}") }
        } finally {
            if (pending.containsKey(commandId)) handler.postDelayed({ pending.remove(commandId)?.descriptor?.close() }, 60_000)
        }
    }

    private fun unavailable(action: String, id: String, request: Pending, reason: String) {
        if (request.completed) return
        if (action == WeChatProbeProtocol.CHECK_IDENTITY_TOKEN) {
            request.completed = true
            request.record.commandReply = "$reason；此候选未确认，未提交图片。"
            ImageSendDiagnostics.update(request.record)
            val job = request.job
            if (job != null && active === job && isCurrent(job.session) && job.flow.cacheReply(request.session, id, false))
                checkNextCandidate(job)
            return
        }
        request.record.commandReply = "$reason；未确认结果，未转搜狗。"
        ImageSendDiagnostics.update(request.record)
        if (action == WeChatProbeProtocol.VERIFY_IDENTITY) identity.timeout(request.session, id)
        val job = request.job
        if (job != null && job.flow.unavailable(request.session, id)) {
            if (job.flow.stage == WeChatTokenFlow.Stage.UNCONFIRMED) {
                job.trace.commandReply = "携带 i_t 的发送$reason；结果未确认，未重发或转搜狗。"
                ImageSendDiagnostics.update(job.trace)
                if (active === job && isCurrent(job.session)) report(job.trace.commandReply)
            } else fail(job, "$action $reason")
        } else if (job == null && isCurrent(request.session) && latestCommandId == id) report("$action $reason；未发送图片。")
    }

    fun onReply(action: String?, data: Bundle?) {
        val id = data?.getString("command_id") ?: return
        val request = pending[id] ?: return
        if (request.action != action || request.completed) return
        request.completed = true
        @Suppress("DEPRECATION")
        val code = WeChatProbeProtocol.replyCode(data.get("command_error_code"))
        @Suppress("DEPRECATION")
        val identifier = if (action == WeChatProbeProtocol.VERIFY_IDENTITY) data.get("str") as? String else null
        val job = request.job
        var message = data.getString("command_error_msg").orEmpty()
        for (secret in listOf(job?.credential?.token, job?.credential?.ownUin, identity.readIdentifier(request.session), identifier)) {
            if (!secret.isNullOrEmpty()) message = message.replace(secret, "[redacted]")
        }
        val verdict = if (action == WeChatProbeProtocol.VERIFY_IDENTITY) {
            if (!identifier.isNullOrEmpty()) "收到非空临时标识，length=${identifier.length}；不是令牌，此命令不发送图片。"
            else "未取得非空临时标识；不能继续动态签发。"
        } else WeChatProbeProtocol.replyVerdict(action.orEmpty(), code, withToken = request.withToken)
        request.record.commandReply = "action=$action command_id=$id code=${code ?: "缺失或类型不支持"} msg=$message\n" +
            "请求 session=${request.session}；回执时 session=${ime.inputSessionVersion}\n$verdict"
        val current = isCurrent(request.session)
        if (!current) request.record.commandReply += "\n旧会话回执，仅归档，不触发发送。"
        ImageSendDiagnostics.update(request.record)
        if (!current) { job?.flow?.cancel(); return }
        if (action == WeChatProbeProtocol.VERIFY_IDENTITY) identity.receive(request.session, id, code, identifier)
        if (job == null) {
            if (latestCommandId == id) report("$action 回执 code=${code ?: "缺失"}\n$verdict")
            return
        }
        if (active !== job) return
        when (action) {
            WeChatProbeProtocol.CHECK_IDENTITY_TOKEN -> {
                val valid = code == 0L && job.credential?.validAt(SystemClock.elapsedRealtime()) == true
                if (job.flow.cacheReply(request.session, id, valid)) {
                    if (valid) authenticationReady(job, reused = true)
                    else checkNextCandidate(job)
                }
            }
            WeChatProbeProtocol.VERIFY_IDENTITY -> {
                if (job.flow.identityReply(request.session, id, !identifier.isNullOrEmpty())) issue(job, id, identifier!!)
                else if (job.flow.stage == WeChatTokenFlow.Stage.FAILED) fail(job, "没有取得临时标识，无法申请令牌")
            }
            WeChatProbeProtocol.VERIFY_IDENTITY_TOKEN -> {
                if (job.flow.verificationReply(request.session, id, code)) {
                    verifyCode = code
                    val credential = job.credential
                    if (credential?.validAt(SystemClock.elapsedRealtime()) != true) fail(job, "微信回复时令牌已过期")
                    else {
                        authenticationReady(job, reused = false)
                    }
                } else if (job.flow.stage == WeChatTokenFlow.Stage.FAILED) {
                    verifyCode = code
                    fail(job, "微信令牌验证 code=${code ?: "缺失"} msg=$message")
                }
            }
            WeChatProbeProtocol.SEND_EMOJI -> if (job.flow.sendReply(request.session, id, code)) {
                if (code == 0L) {
                    if (!job.usageRecorded) {
                        job.usageRecorded = true
                        job.preparedItem?.let(onSent)
                    }
                    job.trace.commandReply = "微信认证/缓存复核通过 → 携带 i_t 的发送返回 0；以聊天实际出现且无确认框为最终验收。"
                    ImageSendDiagnostics.update(job.trace)
                    report(job.trace.commandReply)
                } else if (code == null) report("图片已携带 i_t 递交，但缺少有效业务码；请检查聊天，未转搜狗。")
                else fail(job, "携带 i_t 的发送 code=$code msg=$message")
            }
        }
    }

    fun destroy() {
        destroyed = true
        clearSession()
        tokenClient.close()
        tokenCache.close()
        handler.removeCallbacksAndMessages(null)
        pending.values.forEach { it.descriptor?.close() }
        pending.clear()
        onChanged = {}
    }
}
