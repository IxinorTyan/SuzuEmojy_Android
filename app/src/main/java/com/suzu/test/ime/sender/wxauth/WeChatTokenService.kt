package com.suzu.test.ime.sender.wxauth

import android.app.Service
import android.content.Intent
import android.os.*
import com.suzu.test.BuildConfig
import com.suzu.test.ime.sender.WeChatTokenIpc
import com.suzu.test.ime.sender.WeChatTokenProtocol
import com.suzu.test.ime.sender.WeChatNativeClientVersion
import com.tencent.wetap.business.*
import java.io.File
import java.util.UUID

/** Uses only this package's private directory and newly registered native identity. */
class WeChatTokenService : Service(), WetapBusinessApi.NetworkTaskListener {
    private class Request(val id: String, val identifier: String, val client: Messenger, var taskId: Int = -1)
    private lateinit var thread: HandlerThread
    private lateinit var worker: Handler
    private lateinit var messenger: Messenger
    private var request: Request? = null
    private var loaded = false
    private var initialized = false
    private var ready = false
    private var ownUin = 0L
    private var nativeConsole: com.tencent.mars.xlog.Xlog? = null
    private val deadline = Runnable { failure("原生初始化/令牌签发超时；未提交图片") }

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("SuzuTokenIssuer").apply { start() }
        worker = Handler(thread.looper)
        messenger = Messenger(Handler(thread.looper) { message ->
            when (message.what) {
                WeChatTokenIpc.REQUEST -> {
                    if (request != null) failure("签发请求被新请求替换")
                    val client = message.replyTo
                    if (client != null) {
                        request = Request(message.data.getString("request_id").orEmpty(),
                            message.data.getString("wx_identifier").orEmpty(), client)
                        worker.postDelayed(deadline, 45_000)
                        nativeCall { initializeOrIssue() }
                    }
                }
                WeChatTokenIpc.CANCEL -> if (message.data.getString("request_id") == request?.id) cancel()
            }
            true
        })
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    private fun initializeOrIssue() {
        require(request!!.identifier.isNotEmpty())
        progress("加载 ARM64 原生网络组件；仅使用本应用自身数据")
        WetapBusinessApi.getInstance().setNetworkTaskListener(this)
        loaded = true
        if (BuildConfig.WECHAT_NATIVE_CONSOLE_DIAGNOSTICS) {
            nativeConsole = com.tencent.mars.xlog.Xlog().apply {
                openForInitialization(cacheDir)
            }
        }
        if (ready) { issue(); return }
        if (initialized) { progress("等待原生身份初始化回调"); return }
        val prefs = getSharedPreferences("suzu_native_token_identity", MODE_PRIVATE)
        val installation = prefs.getString("own_installation", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("own_installation", it).commit()
        }
        ownUin = prefs.getLong("own_uin", 0)
        val directory = File(filesDir, "wechat-token-native").apply { mkdirs() }
        val info = BusinessInitInfo().apply {
            uin = ownUin.toString()
            needGetUin = ownUin <= 0
            uniqueId = if (needGetUin) installation else ""
            workDir = directory.absolutePath
            scene = 2
            logLevel = if (BuildConfig.WECHAT_NATIVE_CONSOLE_DIAGNOSTICS) 1 else 4
            useDebugNet = false
            platformBaseMsg = BusinessBaseMsg().apply {
                platform = 1
                systemVersion = Build.VERSION.SDK_INT.toString()
                appVer = WeChatNativeClientVersion.wireVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
                channelId = BuildConfig.APPLICATION_ID
                device = "${Build.MANUFACTURER} ${Build.MODEL}"
                deviceCode = WetapBusinessApi.generate_device_code_v2(installation)
                packageType = 1 // Native normal-distribution wire enum, not an Android package identity.
            }
        }
        progress(if (info.needGetUin) "申请本应用自身 UIN；没有读取官方输入法账号" else "初始化本应用自己保存的 UIN")
        initialized = true
        WetapBusinessApi.initialize(info)
        WetapBusinessApi.net_stop_auto_report_cache()
        WetapBusinessApi.net_set_socket_ready_callback(false)
        WetapBusinessApi.net_update_process_status(1)
        WetapBusinessApi.net_update_screen_status(1)
        WetapBusinessApi.net_handshake_if_needed()
    }

    override fun onInitEnd(error: Int, changedUin: Boolean, uin: Long) {
        worker.post { nativeCall {
            if (error != 0) { failure("原生身份初始化失败 code=$error"); return@nativeCall }
            if (changedUin) {
                if (uin <= 0) { failure("初始化未返回有效自身 UIN"); return@nativeCall }
                ownUin = uin
                getSharedPreferences("suzu_native_token_identity", MODE_PRIVATE).edit().putLong("own_uin", ownUin).commit()
                progress("取得本应用自身 UIN；切换到新身份完成握手（不输出 UIN 原文）")
                WetapBusinessApi.net_reset_uin(ownUin.toString())
                return@nativeCall
            }
            if (uin > 0) ownUin = uin
            if (ownUin <= 0) { failure("初始化完成但没有自身 UIN"); return@nativeCall }
            ready = true
            progress("本应用自身 UIN 初始化完成；准备 GetWxToken")
            issue()
        } }
    }

    private fun issue() {
        closeNativeConsole()
        val current = request ?: return
        if (current.taskId >= 0) return
        val body = WeChatTokenProtocol.request(ownUin.toString(), current.identifier)
        progress("请求 GetWxToken cmd=4814 subtype=25；标识仅传给签发服务，不写日志")
        current.taskId = WetapBusinessApi.net_start_task(4814, 25, body, BusinessTaskOption())
        if (current.taskId < 0) failure("GetWxToken 未能递交 task=${current.taskId}")
    }

    override fun onTaskEnd(id: Int, error: Int, response: ByteArray?, report: ByteArray?, header: String?, extra: String?) {
        worker.post {
            val current = request
            if (current != null && current.taskId == id) nativeCall {
                if (error != 0 || response == null) { failure("GetWxToken 签发失败 code=$error；不输出原始响应"); return@nativeCall }
                val reply = WeChatTokenProtocol.reply(response)
                val expiresAt = Math.addExact(SystemClock.elapsedRealtime(), Math.multiplyExact(reply.expiresInSeconds, 1000))
                respond(WeChatTokenIpc.RESULT, Bundle().apply {
                    putString("own_uin", ownUin.toString())
                    putString("token", reply.token)
                    putLong("expires_at", expiresAt)
                })
                worker.removeCallbacks(deadline)
                request = null
            }
        }
    }

    private fun progress(stage: String) = respond(WeChatTokenIpc.PROGRESS, Bundle().apply { putString("stage", stage) })
    private fun respond(type: Int, body: Bundle) {
        val current = request ?: return
        body.putString("request_id", current.id)
        try { current.client.send(Message.obtain(null, type).apply { data = body }) }
        catch (_: RemoteException) { cancel() }
    }
    private fun failure(reason: String) {
        closeNativeConsole()
        respond(WeChatTokenIpc.ERROR, Bundle().apply { putString("error", reason) })
        cancel()
    }
    private fun cancel() {
        val previous = request
        request = null
        worker.removeCallbacks(deadline)
        if (loaded && previous != null && previous.taskId >= 0) WetapBusinessApi.net_cancel_task(previous.taskId)
    }
    private fun closeNativeConsole() {
        nativeConsole?.closeAfterInitialization()
        nativeConsole = null
    }
    private inline fun nativeCall(block: () -> Unit) {
        try { block() }
        catch (error: LinkageError) { failure("原生组件加载/接口失败：${error.javaClass.simpleName}；ABI=${Build.SUPPORTED_ABIS.joinToString()}") }
        catch (error: Exception) { failure("原生签发处理失败：${error.javaClass.simpleName}；不输出敏感响应") }
    }

    override fun onDestroy() {
        worker.post {
            nativeCall {
                cancel()
                closeNativeConsole()
                if (loaded) {
                    WetapBusinessApi.getInstance().setNetworkTaskListener(null)
                    WetapBusinessApi.finalize1()
                }
            }
            thread.quitSafely()
        }
        super.onDestroy()
    }
    override fun onSocketReady(fd: Int, url: String?) = SocketReadyResult("", 0)
    override fun onGetServerTimeStampEnd(timestamp: Long) = Unit
    override fun onReceiveNotify(type: Int, body: ByteArray?) = Unit
    override fun onReportDBBrokenCheckTriggered() = Unit
    override fun onSwitchServerEnd(success: Boolean) = Unit
    override fun onUploadLogCallBack() = Unit
    override fun onWsConnectionStatusUpdate(connected: Boolean) = Unit
}
