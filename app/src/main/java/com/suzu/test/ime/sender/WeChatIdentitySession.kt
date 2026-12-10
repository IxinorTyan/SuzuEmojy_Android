package com.suzu.test.ime.sender

/** Own verify_identity reply only. No persistence, backend credentials or token substitution. */
internal class WeChatIdentitySession {
    enum class Stage { INACTIVE, READY, REQUESTED, RECEIVED, NO_IDENTIFIER, MISSING_CODE, TIMED_OUT, FAILED }

    private var session: Long? = null
    private var commandId: String? = null
    private var identifier: String? = null
    private var completed = false
    var stage = Stage.INACTIVE
        private set
    var replyCode: Long? = null
        private set

    fun start(session: Long, packageName: String?) {
        clear()
        if (packageName == WeChatProbeProtocol.TARGET) {
            this.session = session
            stage = Stage.READY
        }
    }

    fun clear() {
        session = null
        commandId = null
        identifier = null
        replyCode = null
        completed = false
        stage = Stage.INACTIVE
    }

    fun begin(session: Long, commandId: String): Boolean {
        if (this.session != session) return false
        this.commandId = commandId
        identifier = null
        replyCode = null
        completed = false
        stage = Stage.REQUESTED
        return true
    }

    fun receive(session: Long, commandId: String, code: Long?, value: Any?): Boolean {
        if (!matches(session, commandId) || completed) return false
        completed = true
        replyCode = code
        identifier = (value as? String)?.takeIf { it.isNotEmpty() }
        stage = when {
            identifier != null -> Stage.RECEIVED
            code == null -> Stage.MISSING_CODE
            else -> Stage.NO_IDENTIFIER
        }
        return true
    }

    fun timeout(session: Long, commandId: String): Boolean {
        if (!matches(session, commandId) || completed) return false
        stage = Stage.TIMED_OUT
        return true
    }

    fun fail(session: Long, commandId: String): Boolean {
        if (!matches(session, commandId) || completed) return false
        completed = true
        stage = Stage.FAILED
        return true
    }

    fun readIdentifier(session: Long): String? = if (this.session == session) identifier else null

    fun summary(): String = when (stage) {
        Stage.INACTIVE -> "身份标识：无有效微信输入会话，未保留标识。"
        Stage.READY -> "身份标识：尚未获取；点击「获取标识」。"
        Stage.REQUESTED -> "身份标识：请求中，session=$session。"
        Stage.RECEIVED -> "身份标识：已获取并仅保留在当前会话内存，length=${identifier!!.length}，code=${replyCode ?: "缺失"}；不是令牌，后续认证另见令牌阶段。"
        Stage.NO_IDENTIFIER -> "身份标识：回执 code=$replyCode，未收到非空 String 标识；未完成令牌认证。"
        Stage.MISSING_CODE -> "身份标识：回执缺少错误码且没有非空 String 标识。"
        Stage.TIMED_OUT -> "身份标识：5 秒内没有匹配回执，未确认。"
        Stage.FAILED -> "身份标识：请求递交失败，未确认。"
    }

    private fun matches(session: Long, commandId: String): Boolean =
        this.session == session && this.commandId == commandId
}
