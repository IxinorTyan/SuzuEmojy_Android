package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatQueuedImageTest {
    @Test fun prewarmingWithoutUserChoiceCannotPrepareAnything() {
        val queued = WeChatQueuedImage<String>(12)
        assertTrue(queued.empty())
        assertNull(queued.beginPreparing(12))
    }
    @Test fun oneClickDuringWarmupIsPreparedExactlyOnce() {
        val queued = WeChatQueuedImage<String>(12)
        assertTrue(queued.offer(12, "first"))
        assertFalse(queued.offer(12, "second"))
        assertEquals("first", queued.beginPreparing(12))
        assertNull(queued.beginPreparing(12))
        assertFalse(queued.offer(12, "third"))
    }
    @Test fun sessionChangeCannotCarryImageToAnotherChat() {
        val queued = WeChatQueuedImage<String>(12)
        assertFalse(queued.offer(13, "wrong"))
        assertTrue(queued.offer(12, "first"))
        assertNull(queued.beginPreparing(13))
        queued.cancel()
        assertNull(queued.beginPreparing(12))
        assertFalse(queued.offer(12, "late"))
    }
    @Test fun directClickPathAlsoPreparesOnlyOnce() {
        val queued = WeChatQueuedImage(12, "first")
        assertFalse(queued.empty())
        assertEquals("first", queued.beginPreparing(12))
        assertNull(queued.beginPreparing(12))
    }
}
