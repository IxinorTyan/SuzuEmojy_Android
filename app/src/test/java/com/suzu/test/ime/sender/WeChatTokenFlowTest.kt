package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatTokenFlowTest {
    @Test fun cacheMustBeCheckedBeforeCrossSessionPreparation() {
        val flow = WeChatTokenFlow(12)
        assertTrue(flow.beginCacheCheck("check"))
        assertFalse(flow.beginSend("send"))
        assertFalse(flow.cacheReply(13, "check", true))
        assertFalse(flow.cacheReply(12, "other", true))
        assertTrue(flow.cacheReply(12, "check", true))
        assertEquals(WeChatTokenFlow.Stage.PREPARING, flow.stage)
        assertFalse(flow.cacheReply(12, "check", true))
        assertTrue(flow.beginSend("send"))
    }
    @Test fun rejectedCandidateMayTryAnotherWithoutSubmittingImage() {
        val flow = WeChatTokenFlow(12)
        flow.beginCacheCheck("first-account")
        assertTrue(flow.cacheReply(12, "first-account", false))
        assertFalse(flow.beginSend("send"))
        assertTrue(flow.beginCacheCheck("second-account"))
        assertFalse(flow.cacheReply(12, "first-account", true))
        assertTrue(flow.cacheReply(12, "second-account", true))
    }
    @Test fun rejectedOrTimedOutChecksCanStartFreshIdentityButLateChecksCannotAuthorize() {
        val flow = WeChatTokenFlow(12)
        flow.beginCacheCheck("check")
        flow.cacheReply(12, "check", false)
        assertTrue(flow.beginIdentity("identity"))
        assertFalse(flow.cacheReply(12, "check", true))
        assertFalse(flow.beginSend("send"))
    }
    @Test fun cancelledPrewarmCannotConsumeCheckOrSend() {
        val flow = WeChatTokenFlow(12)
        flow.beginCacheCheck("check")
        flow.cancel()
        assertFalse(flow.cacheReply(12, "check", true))
        assertFalse(flow.beginSend("send"))
    }
    private fun identity() = WeChatTokenFlow(12).apply { beginIdentity("identity") }
    private fun issuing() = identity().apply { identityReply(12, "identity", true) }
    private fun verifying() = issuing().apply { beginVerification(12, "verify") }
    private fun preparing() = verifying().apply { verificationReply(12, "verify", 0) }
    private fun sending() = preparing().apply { beginSend("send") }

    @Test fun cannotSendBeforeAuthentication() {
        for (flow in listOf(WeChatTokenFlow(12), identity(), issuing(), verifying())) assertFalse(flow.beginSend("send"))
    }
    @Test fun fullChainRequiresRealIdentifierThenVerificationZero() {
        val flow = identity()
        assertTrue(flow.identityReply(12, "identity", true))
        assertEquals(WeChatTokenFlow.Stage.ISSUING, flow.stage)
        assertTrue(flow.beginVerification(12, "verify"))
        assertTrue(flow.verificationReply(12, "verify", 0))
        assertTrue(flow.beginSend("send"))
        assertTrue(flow.sendReply(12, "send", 0))
        assertEquals(WeChatTokenFlow.Stage.SENT, flow.stage)
    }
    @Test fun receivingIdentifierDoesNotAuthorizeImage() {
        val flow = issuing()
        assertFalse(flow.beginSend("send"))
        assertEquals(WeChatTokenFlow.Stage.ISSUING, flow.stage)
    }
    @Test fun noIdentifierStopsWithoutTokenOrImage() {
        val flow = identity()
        assertFalse(flow.identityReply(12, "identity", false))
        assertTrue(flow.terminal())
        assertFalse(flow.beginVerification(12, "verify"))
    }
    @Test fun duplicateIdentityCannotTriggerSecondIssuance() {
        val flow = issuing()
        assertFalse(flow.identityReply(12, "identity", true))
        assertTrue(flow.beginVerification(12, "verify"))
        assertFalse(flow.beginVerification(12, "verify-again"))
    }
    @Test fun wrongIdentitySessionOrIdDoesNotAdvance() {
        val flow = identity()
        assertFalse(flow.identityReply(13, "identity", true))
        assertFalse(flow.identityReply(12, "other", true))
        assertEquals(WeChatTokenFlow.Stage.IDENTITY, flow.stage)
    }
    @Test fun wrongSessionCannotAttachIssuedToken() {
        val flow = issuing()
        assertFalse(flow.beginVerification(13, "verify"))
        assertEquals(WeChatTokenFlow.Stage.ISSUING, flow.stage)
    }
    @Test fun verificationNonzeroOrMissingNeverPreparesImage() {
        for (code in listOf(null, -1L, 1L, 2L, 6L, 7L, 100L)) {
            val flow = verifying()
            assertFalse(flow.verificationReply(12, "verify", code))
            assertEquals(WeChatTokenFlow.Stage.FAILED, flow.stage)
            assertFalse(flow.beginSend("send"))
        }
    }
    @Test fun wrongVerificationIdOrSessionDoesNotConsumeResult() {
        val flow = verifying()
        assertFalse(flow.verificationReply(13, "verify", 0))
        assertFalse(flow.verificationReply(12, "other", 0))
        assertTrue(flow.verificationReply(12, "verify", 0))
    }
    @Test fun duplicateVerificationCannotPrepareTwice() {
        val flow = preparing()
        assertFalse(flow.verificationReply(12, "verify", 0))
        assertTrue(flow.beginSend("send"))
        assertFalse(flow.beginSend("send-again"))
    }
    @Test fun identityAndVerificationTimeoutStopLateReplies() {
        val first = identity()
        assertTrue(first.unavailable(12, "identity"))
        assertFalse(first.identityReply(12, "identity", true))
        val second = verifying()
        assertTrue(second.unavailable(12, "verify"))
        assertFalse(second.verificationReply(12, "verify", 0))
        assertFalse(second.beginSend("send"))
    }
    @Test fun nativeIssuanceFailureStopsFlow() {
        val flow = issuing()
        flow.fail()
        assertTrue(flow.terminal())
        assertFalse(flow.beginVerification(12, "verify"))
    }
    @Test fun cachedCredentialPathStillPermitsOnlyOneImageSubmission() {
        val flow = WeChatTokenFlow(12)
        assertTrue(flow.useCachedCredential())
        assertTrue(flow.beginSend("send"))
        assertFalse(flow.beginSend("send-again"))
        assertFalse(flow.beginIdentity("identity"))
    }
    @Test fun cannotSwitchToCacheDuringExistingAuthentication() {
        assertFalse(identity().useCachedCredential())
        assertFalse(issuing().useCachedCredential())
        assertFalse(verifying().useCachedCredential())
    }
    @Test fun imageTimeoutIsUnconfirmedAndNeverRetries() {
        val flow = sending()
        assertTrue(flow.unavailable(12, "send"))
        assertEquals(WeChatTokenFlow.Stage.UNCONFIRMED, flow.stage)
        assertFalse(flow.beginSend("send-again"))
        assertTrue(flow.sendReply(12, "send", 0))
        assertEquals(WeChatTokenFlow.Stage.SENT, flow.stage)
    }
    @Test fun imageErrorStopsInsteadOfFallingBack() {
        for (code in listOf(-1L, 1L, 2L, 6L, 7L)) {
            val flow = sending()
            assertTrue(flow.sendReply(12, "send", code))
            assertTrue(flow.terminal())
            assertFalse(flow.beginSend("send-again"))
        }
    }
    @Test fun wrongImageReplyCannotClaimSuccess() {
        val flow = sending()
        assertFalse(flow.sendReply(13, "send", 0))
        assertFalse(flow.sendReply(12, "other", 0))
        assertEquals(WeChatTokenFlow.Stage.SENDING, flow.stage)
    }
    @Test fun allActiveStagesCanBeCancelledWithoutLateSend() {
        for (flow in listOf(identity(), issuing(), verifying(), preparing(), sending())) {
            flow.cancel()
            assertEquals(WeChatTokenFlow.Stage.CANCELLED, flow.stage)
            assertFalse(flow.identityReply(12, "identity", true))
            assertFalse(flow.beginVerification(12, "verify"))
            assertFalse(flow.verificationReply(12, "verify", 0))
            assertFalse(flow.beginSend("send"))
            assertFalse(flow.sendReply(12, "send", 0))
        }
    }
    @Test fun transportFailureCannotOverwriteSynchronousSuccessOrLaterStage() {
        val flow = preparing()
        assertFalse(flow.unavailable(12, "verify"))
        flow.beginSend("send")
        flow.sendReply(12, "send", 0)
        assertFalse(flow.unavailable(12, "send"))
        flow.fail()
        flow.cancel()
        assertEquals(WeChatTokenFlow.Stage.SENT, flow.stage)
    }
}
