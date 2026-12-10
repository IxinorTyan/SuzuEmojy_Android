package com.suzu.test.ime.sender

/** Negotiate before sending. No version numbers or send-error-code allowlists. */
internal class WeChatSendAttempt(private val session: Long, private val identitySupported: Boolean) {
    enum class State {
        READY, IDENTITY_PENDING, IMAGE_READY, IMAGE_PENDING, IMAGE_UNCONFIRMED,
        LEGACY_READY, LEGACY_SUBMITTED, SUCCEEDED, REJECTED, CANCELLED
    }
    enum class Decision { CHECK_IDENTITY, SEND_NEW, USE_LEGACY, NEW_SUCCESS, STOP, IGNORE }

    var state = State.READY
        private set
    private var identityCommandId: String? = null
    private var imageCommandId: String? = null

    fun begin(commandId: String): Decision {
        if (state != State.READY) return Decision.IGNORE
        identityCommandId = commandId
        state = if (identitySupported) State.IDENTITY_PENDING else State.LEGACY_READY
        return if (identitySupported) Decision.CHECK_IDENTITY else Decision.USE_LEGACY
    }

    fun identityReply(session: Long, commandId: String, code: Long?): Decision {
        if (this.session != session || identityCommandId != commandId || state != State.IDENTITY_PENDING) {
            return Decision.IGNORE
        }
        // Identity checking never sends the image; no authorization means legacy can be used safely.
        state = if (code == 0L) State.IMAGE_READY else State.LEGACY_READY
        return if (code == 0L) Decision.SEND_NEW else Decision.USE_LEGACY
    }

    fun identityUnavailable(session: Long, commandId: String): Decision = identityReply(session, commandId, null)

    fun beginImage(session: Long, commandId: String): Boolean {
        if (this.session != session || state != State.IMAGE_READY) return false
        imageCommandId = commandId
        state = State.IMAGE_PENDING
        return true
    }

    fun imageReply(session: Long, commandId: String, code: Long?): Decision {
        if (!matchesImage(session, commandId)) return Decision.IGNORE
        state = when (code) {
            0L -> State.SUCCEEDED
            null -> State.IMAGE_UNCONFIRMED
            else -> State.REJECTED
        }
        return if (code == 0L) Decision.NEW_SUCCESS else Decision.STOP
    }

    fun imageUnconfirmed(session: Long, commandId: String) {
        if (matchesImage(session, commandId)) state = State.IMAGE_UNCONFIRMED
    }

    fun beginLegacy(session: Long): Boolean {
        if (this.session != session || state != State.LEGACY_READY) return false
        state = State.LEGACY_SUBMITTED
        return true
    }

    fun cancel() {
        when (state) {
            State.READY, State.IDENTITY_PENDING, State.IMAGE_READY, State.IMAGE_PENDING,
            State.IMAGE_UNCONFIRMED, State.LEGACY_READY -> state = State.CANCELLED
            else -> Unit
        }
    }

    private fun matchesImage(session: Long, commandId: String): Boolean =
        this.session == session && imageCommandId == commandId &&
            (state == State.IMAGE_PENDING || state == State.IMAGE_UNCONFIRMED)
}
