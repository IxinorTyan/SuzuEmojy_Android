package com.suzu.test.ime.sender

/** The token experiment never substitutes a successful legacy send for a failed authentication. */
internal class WeChatTokenFlow(val session: Long) {
    enum class Stage { READY, CHECKING, IDENTITY, ISSUING, VERIFYING, PREPARING, SENDING, UNCONFIRMED, SENT, FAILED, CANCELLED }
    var stage = Stage.READY
        private set
    private var commandId: String? = null

    fun beginIdentity(id: String): Boolean = move(Stage.READY, Stage.IDENTITY, id)
    fun useCachedCredential(): Boolean = move(Stage.READY, Stage.PREPARING, null)
    fun beginCacheCheck(id: String): Boolean = move(Stage.READY, Stage.CHECKING, id)

    fun cacheReply(session: Long, id: String, valid: Boolean): Boolean {
        if (!matches(Stage.CHECKING, session, id)) return false
        stage = if (valid) Stage.PREPARING else Stage.READY
        commandId = null
        return true
    }

    fun identityReply(session: Long, id: String, hasIdentifier: Boolean): Boolean {
        if (!matches(Stage.IDENTITY, session, id)) return false
        stage = if (hasIdentifier) Stage.ISSUING else Stage.FAILED
        return hasIdentifier
    }

    fun beginVerification(session: Long, id: String): Boolean {
        if (this.session != session) return false
        return move(Stage.ISSUING, Stage.VERIFYING, id)
    }

    fun verificationReply(session: Long, id: String, code: Long?): Boolean {
        if (!matches(Stage.VERIFYING, session, id)) return false
        stage = if (code == 0L) Stage.PREPARING else Stage.FAILED
        return code == 0L
    }

    fun beginSend(id: String): Boolean = move(Stage.PREPARING, Stage.SENDING, id)

    fun sendReply(session: Long, id: String, code: Long?): Boolean {
        if (this.session != session || commandId != id || stage !in listOf(Stage.SENDING, Stage.UNCONFIRMED)) return false
        stage = when (code) {
            0L -> Stage.SENT
            null -> Stage.UNCONFIRMED
            else -> Stage.FAILED
        }
        return true
    }

    fun unavailable(session: Long, id: String): Boolean {
        if (this.session != session || commandId != id) return false
        if (stage == Stage.SENDING) {
            stage = Stage.UNCONFIRMED
            return true
        }
        if (stage != Stage.IDENTITY && stage != Stage.VERIFYING) return false
        stage = Stage.FAILED
        return true
    }

    fun fail() {
        if (!terminal()) stage = Stage.FAILED
    }

    fun cancel() {
        if (!terminal()) stage = Stage.CANCELLED
    }

    fun terminal() = stage in listOf(Stage.SENT, Stage.FAILED, Stage.CANCELLED)

    private fun matches(expected: Stage, session: Long, id: String) =
        stage == expected && this.session == session && commandId == id

    private fun move(from: Stage, to: Stage, id: String?): Boolean {
        if (stage != from) return false
        stage = to
        commandId = id
        return true
    }
}
