package com.suzu.test.ime.sender

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock

internal object WeChatTokenIpc {
    const val REQUEST = 1
    const val CANCEL = 2
    const val PROGRESS = 11
    const val RESULT = 12
    const val ERROR = 13
    const val SERVICE = "com.suzu.test.ime.sender.wxauth.WeChatTokenService"
}

/** Private bound-service IPC; native crashes cannot bring down the keyboard process. */
internal class WeChatTokenClient(context: Context) {
    private val context = context.applicationContext
    private class Request(val id: String, val identifier: String,
        val progress: (String) -> Unit, val result: (WeChatTokenCredential?, String?) -> Unit)
    private val handler = Handler(Looper.getMainLooper())
    private var request: Request? = null
    private var remote: Messenger? = null
    private var bound = false
    private val timeout = Runnable { finish(null, "原生签发进程 50 秒内未完成；未提交图片") }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        val current = request
        if (current != null && message.data.getString("request_id") == current.id) {
            when (message.what) {
                WeChatTokenIpc.PROGRESS -> current.progress(message.data.getString("stage").orEmpty())
                WeChatTokenIpc.ERROR -> finish(null, message.data.getString("error") ?: "签发失败")
                WeChatTokenIpc.RESULT -> {
                    val credential = WeChatTokenCredential(message.data.getString("own_uin").orEmpty(),
                        message.data.getString("token").orEmpty(), message.data.getLong("expires_at"))
                    if (credential.validAt(SystemClock.elapsedRealtime())) finish(credential, null)
                    else finish(null, "原生签发回复未包含有效令牌及有效期")
                }
            }
        }
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            remote = Messenger(binder)
            sendRequest()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            finish(null, "原生签发进程断开或崩溃；键盘未提交图片")
            unbind()
        }
        override fun onNullBinding(name: ComponentName) {
            finish(null, "原生签发服务未提供连接")
            unbind()
        }
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    }

    fun request(id: String, identifier: String, progress: (String) -> Unit,
        result: (WeChatTokenCredential?, String?) -> Unit) {
        check(request == null) { "Only one native token request at a time" }
        request = Request(id, identifier, progress, result)
        handler.postDelayed(timeout, 50_000)
        if (remote != null) sendRequest()
        else if (!bound) {
            try {
                bound = context.bindService(Intent().setComponent(ComponentName(context.packageName, WeChatTokenIpc.SERVICE)),
                    connection, Context.BIND_AUTO_CREATE)
                if (!bound) finish(null, "无法启动原生签发服务")
            } catch (e: Exception) {
                finish(null, "启动签发服务失败：${e.javaClass.simpleName}")
            }
        }
    }

    private fun sendRequest() {
        val current = request ?: return
        try {
            remote?.send(Message.obtain(null, WeChatTokenIpc.REQUEST).apply {
                replyTo = replies
                data = Bundle().apply {
                    putString("request_id", current.id)
                    putString("wx_identifier", current.identifier)
                }
            })
        } catch (_: RemoteException) {
            finish(null, "签发服务连接失败；未提交图片")
        }
    }

    fun cancel() {
        val current = request
        request = null
        handler.removeCallbacks(timeout)
        if (current != null) try {
            remote?.send(Message.obtain(null, WeChatTokenIpc.CANCEL).apply {
                data = Bundle().apply { putString("request_id", current.id) }
            })
        } catch (_: RemoteException) { /* Worker is already gone. */ }
    }

    private fun finish(credential: WeChatTokenCredential?, error: String?) {
        val current = request ?: return
        cancel()
        if (error != null) unbind()
        current.result(credential, error)
    }

    private fun unbind() {
        if (bound) context.unbindService(connection)
        bound = false
        remote = null
    }

    fun close() {
        cancel()
        unbind()
    }
}
