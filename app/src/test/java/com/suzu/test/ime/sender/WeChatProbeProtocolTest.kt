package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatProbeProtocolTest {
    @Test fun preflightUsesCapabilityHintsNotVersionOrExactMask() {
        for (ability in listOf(1L, 3L, 7L, 8L, 15L)) {
            assertTrue(WeChatProbeProtocol.supportsIdentityPreflight(true, ability))
        }
        assertFalse(WeChatProbeProtocol.supportsIdentityPreflight(false, 7))
        assertFalse(WeChatProbeProtocol.supportsIdentityPreflight(true, 0))
        assertFalse(WeChatProbeProtocol.supportsIdentityPreflight(false, 0))
    }

    @Test fun wrongReplyCodeTypeCannotBecomeDefaultSuccess() {
        assertEquals(0L, WeChatProbeProtocol.replyCode(0L))
        assertEquals(2L, WeChatProbeProtocol.replyCode(2))
        for (value in listOf(null, "0", 0.0, false)) {
            assertNull(WeChatProbeProtocol.replyCode(value))
        }
    }

    @Test fun emojiFileFieldsMatchWeType() {
        assertEquals("thumbPath", WeChatProbeProtocol.fileKey("send_big_emoji", false))
        assertEquals("thumbPFD", WeChatProbeProtocol.fileKey("send_big_emoji", true))
    }

    @Test fun verifyFileFieldsMatchWeType() {
        assertEquals("path", WeChatProbeProtocol.fileKey("verify_file", false))
        assertEquals("pfd", WeChatProbeProtocol.fileKey("verify_file", true))
    }

    @Test fun repliesMustMatchActionAndSession() {
        assertTrue(WeChatProbeProtocol.acceptsReply("send_big_emoji", 4, "send_big_emoji", 4))
        assertFalse(WeChatProbeProtocol.acceptsReply("send_big_emoji", 4, "verify_file", 4))
        assertFalse(WeChatProbeProtocol.acceptsReply("send_big_emoji", 4, "send_big_emoji", 5))
    }

    @Test fun identityMetadataDistinguishesMissingNullEmptyAndNonempty() {
        assertEquals("str: present=false", WeChatProbeProtocol.fieldSummary("str", false, null))
        assertEquals("str: present=true type=null", WeChatProbeProtocol.fieldSummary("str", true, null))
        assertEquals("str: present=true type=String length=0 empty=true", WeChatProbeProtocol.fieldSummary("str", true, ""))
        assertEquals("str: present=true type=String length=6 empty=false", WeChatProbeProtocol.fieldSummary("str", true, "secret"))
    }

    @Test fun sensitiveFieldsNeverExposeRawValues() {
        for (key in listOf("str", "i_t", "token")) {
            val summary = WeChatProbeProtocol.fieldSummary(key, true, "private-identifier-123")
            assertFalse(summary.contains("private-identifier-123"))
            assertTrue(summary.contains("length=22"))
        }
        val value = object {
            override fun toString(): String = error("Must never stringify an identity value")
        }
        assertTrue(WeChatProbeProtocol.fieldSummary("str", true, value).contains("非 String"))
    }

    @Test fun nonStringIdentityFieldReportsTypeWithoutValue() {
        val summary = WeChatProbeProtocol.fieldSummary("str", true, 123456789L)
        assertTrue(summary.contains("type=Long"))
        assertFalse(summary.contains("123456789"))
    }

    @Test fun fileVerificationNeverClaimsIdentityOrSendingSuccess() {
        val verdict = WeChatProbeProtocol.replyVerdict("verify_file", 0)
        assertTrue(verdict.contains("文件验证通过"))
        assertTrue(verdict.contains("不代表身份或发送通过"))
        assertTrue(verdict.contains("此命令不发送表情"))
        assertFalse(verdict.contains("当前聊天"))
    }

    @Test fun nonzeroIdentityWithIdentifierIsNotCompletedAuthentication() {
        val verdict = WeChatProbeProtocol.replyVerdict("verify_identity", 2, "private-identifier")
        assertTrue(verdict.contains("收到非空身份标识"))
        assertTrue(verdict.contains("认证未完成"))
        assertTrue(verdict.contains("此命令不发送表情"))
        assertFalse(verdict.contains("private-identifier"))
    }

    @Test fun nonzeroIdentityWithoutIdentifierDoesNotClaimSignatureRejection() {
        for (value in listOf(null, "", 123L)) {
            val verdict = WeChatProbeProtocol.replyVerdict("verify_identity", 2, value)
            assertTrue(verdict.contains("未收到非空 String 标识"))
            assertTrue(verdict.contains("不能断言是签名拒绝"))
        }
    }

    @Test fun zeroIdentityDoesNotClaimTokenOrSendApproval() {
        val verdict = WeChatProbeProtocol.replyVerdict("verify_identity", 0)
        assertTrue(verdict.contains("未进行令牌验证"))
        assertTrue(verdict.contains("不能保证发送获准"))
    }

    @Test fun missingReplyCodeIsUnconfirmedForEveryCommand() {
        for (action in listOf("send_big_emoji", "verify_file", "verify_identity")) {
            assertTrue(WeChatProbeProtocol.replyVerdict(action, null).contains("缺少错误码"))
        }
    }

    @Test fun sendReceiptRequiresObservedChatResultEvenWhenZero() {
        assertTrue(WeChatProbeProtocol.replyVerdict("send_big_emoji", 0).contains("以当前聊天为准"))
        val failed = WeChatProbeProtocol.replyVerdict("send_big_emoji", 2)
        assertTrue(failed.contains("不携带 i_t"))
        assertTrue(failed.contains("不能仅凭错误码确定拒绝原因"))
    }
}
