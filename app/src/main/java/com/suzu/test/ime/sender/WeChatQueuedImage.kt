package com.suzu.test.ime.sender

/** One user choice tied to one input session. Prewarming alone never creates a choice. */
internal class WeChatQueuedImage<T>(private val session: Long, initial: T? = null) {
    private var value: T? = initial
    private var preparing = false
    private var cancelled = false

    fun empty() = value == null && !cancelled

    fun offer(currentSession: Long, item: T): Boolean {
        if (session != currentSession || cancelled || value != null) return false
        value = item
        return true
    }

    fun beginPreparing(currentSession: Long): T? {
        if (session != currentSession || cancelled || preparing) return null
        val item = value ?: return null
        preparing = true
        return item
    }

    fun cancel() { cancelled = true; value = null }
}
