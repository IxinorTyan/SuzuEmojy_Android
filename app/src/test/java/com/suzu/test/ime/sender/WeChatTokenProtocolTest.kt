package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class WeChatTokenProtocolTest {
    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var remaining = value
        while (remaining ushr 7 != 0L) {
            out.write((remaining and 127).toInt() or 128)
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
        return out.toByteArray()
    }
    private fun response(token: String = "unit-test-token", expiry: Long = 120): ByteArray {
        val text = token.toByteArray(Charsets.UTF_8)
        return byteArrayOf(10) + varint(text.size.toLong()) + text + byteArrayOf(16) + varint(12345678) + byteArrayOf(24) + varint(expiry)
    }
    private fun rejected(bytes: ByteArray) {
        try { WeChatTokenProtocol.reply(bytes); fail("Malformed or incomplete reply accepted") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
        catch (_: java.nio.charset.CharacterCodingException) { }
    }

    @Test fun requestUsesOwnUinAndCurrentWxIdentifierAtCanonicalFieldNumbers() {
        assertArrayEquals(byteArrayOf(10, 3, 49, 50, 51, 18, 2, 119, 120), WeChatTokenProtocol.request("123", "wx"))
    }
    @Test fun longAndUnicodeIdentifierLengthsAreUtf8Varints() {
        val identifier = "标".repeat(60)
        val bytes = WeChatTokenProtocol.request("123", identifier)
        assertEquals(18, bytes[5].toInt())
        assertEquals(180, bytes[6].toInt() and 255)
        assertEquals(1, bytes[7].toInt())
        assertEquals(identifier, bytes.copyOfRange(8, bytes.size).toString(Charsets.UTF_8))
    }
    @Test fun refusesInventedEmptyOrNonpositiveNativeIdentity() {
        for (uin in listOf("", "0", "-1", "not-a-uin")) {
            try { WeChatTokenProtocol.request(uin, "wx"); fail("Invalid own identity accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test(expected = IllegalArgumentException::class) fun refusesEmptyWxIdentifier() {
        WeChatTokenProtocol.request("123", "")
    }
    @Test fun responseReadsTokenAndExpiryAndSkipsTimestamp() {
        val reply = WeChatTokenProtocol.reply(response())
        assertEquals("unit-test-token", reply.token)
        assertEquals(120L, reply.expiresInSeconds)
    }
    @Test fun supportsLongUtf8Tokens() {
        val token = "令牌".repeat(100)
        assertEquals(token, WeChatTokenProtocol.reply(response(token)).token)
    }
    @Test fun skipsUnknownProtobufFields() {
        val unknown = byteArrayOf(32, 1, 42, 3, 1, 2, 3, 49) + ByteArray(8) + byteArrayOf(61) + ByteArray(4)
        assertEquals("unit-test-token", WeChatTokenProtocol.reply(unknown + response()).token)
    }
    @Test fun duplicateTokenAndExpiryUseLastValueLikeProtobuf() {
        val reply = WeChatTokenProtocol.reply(response("first", 10) + response("second", 20))
        assertEquals("second", reply.token)
        assertEquals(20L, reply.expiresInSeconds)
    }
    @Test fun missingOrEmptyTokenIsNotASuccessfulIssuance() {
        rejected(byteArrayOf(24, 120))
        rejected(response(""))
        rejected(byteArrayOf())
    }
    @Test fun missingZeroNegativeOrOverflowingExpiryIsRejected() {
        rejected(byteArrayOf(10, 1, 120))
        rejected(response(expiry = 0))
        rejected(response(expiry = -1))
        rejected(response(expiry = Long.MAX_VALUE))
    }
    @Test fun truncatedAndOverflowingVarintsAreRejected() {
        rejected(byteArrayOf(10, -128))
        rejected(byteArrayOf(24) + ByteArray(10) { -1 })
        rejected(byteArrayOf(10, 5, 1))
    }
    @Test fun invalidTagsAndUnsupportedWireTypesAreRejected() {
        rejected(byteArrayOf(0))
        rejected(byteArrayOf(3))
        rejected(byteArrayOf(11))
        rejected(byteArrayOf(14))
    }
    @Test fun malformedUtf8IsRejected() { rejected(byteArrayOf(10, 1, -1, 24, 120)) }
    @Test fun responseAndCredentialStringificationNeverLeaksSecrets() {
        val reply = WeChatTokenProtocol.reply(response("sensitive-unit-test-token"))
        val credential = WeChatTokenCredential("123456789", reply.token, 5000)
        assertFalse(reply.toString().contains(reply.token))
        assertFalse(credential.toString().contains(reply.token))
        assertFalse(credential.toString().contains("123456789"))
    }
    @Test fun credentialExpiresAtMonotonicDeadlineWithoutGraceOrFakeDefault() {
        val credential = WeChatTokenCredential("123", "token", 5000)
        assertTrue(credential.validAt(4999))
        assertFalse(credential.validAt(5000))
        assertFalse(credential.validAt(5001))
        assertFalse(WeChatTokenCredential("0", "token", 5000).validAt(1))
        assertFalse(WeChatTokenCredential("123", "", 5000).validAt(1))
    }
}
