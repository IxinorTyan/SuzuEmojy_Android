package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatTokenCacheSnapshotTest {
    private fun credential(token: String = "test-token", expiry: Long = 6_000) = WeChatTokenCredential("123", token, expiry)

    @Test fun processRestartUsesRemainingLifetimeNotFullLifetime() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential()), 1_000, 100_000)
        val restored = WeChatTokenCacheSnapshot.decode(bytes, 3_000, 102_000).single()
        assertEquals(6_000, restored.expiresAt)
        assertEquals("123", restored.ownUin)
        assertEquals("test-token", restored.token)
    }

    @Test fun rebootRebasesDeadlineOntoNewMonotonicClock() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential()), 1_000, 100_000)
        val restored = WeChatTokenCacheSnapshot.decode(bytes, 100, 101_000).single()
        assertEquals(4_100, restored.expiresAt)
    }

    @Test fun expiredCacheNeverComesBackAfterRestart() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential()), 1_000, 100_000)
        assertTrue(WeChatTokenCacheSnapshot.decode(bytes, 100, 105_000).isEmpty())
        assertTrue(WeChatTokenCacheSnapshot.decode(bytes, 100, 106_000).isEmpty())
    }

    @Test fun clockRollbackInvalidatesCacheInsteadOfExtendingIt() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential()), 1_000, 100_000)
        assertTrue(WeChatTokenCacheSnapshot.decode(bytes, 100, 99_999).isEmpty())
    }

    @Test fun entriesAreBoundedAndDuplicateTokensRemoved() {
        val entries = listOf(credential("a"), credential("a"), credential("b"), credential("c"), credential("d"), credential("e"))
        val bytes = WeChatTokenCacheSnapshot.encode(entries, 1_000, 100_000)
        assertEquals(listOf("a", "b", "c", "d"), WeChatTokenCacheSnapshot.decode(bytes, 1_000, 100_000).map { it.token })
    }

    @Test fun invalidOrAlreadyExpiredCredentialsAreNotSaved() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential(expiry = 1_000),
            WeChatTokenCredential("0", "x", 6_000), WeChatTokenCredential("123", "", 6_000)), 1_000, 100_000)
        assertTrue(WeChatTokenCacheSnapshot.decode(bytes, 1_000, 100_000).isEmpty())
    }

    @Test(expected = IllegalArgumentException::class) fun unknownFormatIsRejected() {
        WeChatTokenCacheSnapshot.decode(byteArrayOf(0, 0, 0, 2), 0, 0)
    }

    @Test(expected = java.io.EOFException::class) fun truncatedSnapshotIsRejected() {
        val bytes = WeChatTokenCacheSnapshot.encode(listOf(credential()), 1_000, 100_000)
        WeChatTokenCacheSnapshot.decode(bytes.copyOf(bytes.size - 1), 0, 100_000)
    }
}
