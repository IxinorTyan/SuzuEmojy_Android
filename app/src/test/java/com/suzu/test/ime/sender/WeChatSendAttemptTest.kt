package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatSendAttemptTest {
    private fun attempt() = WeChatSendAttempt(12, true).apply { begin("identity-1") }
    private fun sending() = attempt().apply {
        identityReply(12, "identity-1", 0)
        beginImage(12, "image-1")
    }

    @Test fun capabilityStartsIdentityOnly() {
        val flow = WeChatSendAttempt(12, true)
        assertEquals(WeChatSendAttempt.Decision.CHECK_IDENTITY, flow.begin("identity-1"))
        assertEquals(WeChatSendAttempt.State.IDENTITY_PENDING, flow.state)
        assertFalse(flow.beginImage(12, "image-1"))
        assertFalse(flow.beginLegacy(12))
    }

    @Test fun absentCapabilityUsesLegacyWithoutNewImage() {
        val flow = WeChatSendAttempt(12, false)
        assertEquals(WeChatSendAttempt.Decision.USE_LEGACY, flow.begin("identity-1"))
        assertTrue(flow.beginLegacy(12))
        assertFalse(flow.beginImage(12, "image-1"))
    }

    @Test fun identityApprovalPermitsOneNewImage() {
        val flow = attempt()
        assertEquals(WeChatSendAttempt.Decision.SEND_NEW, flow.identityReply(12, "identity-1", 0))
        assertTrue(flow.beginImage(12, "image-1"))
        assertFalse(flow.beginImage(12, "image-2"))
        assertFalse(flow.beginLegacy(12))
    }

    @Test fun allOtherIdentityResultsCanUseLegacyWithoutErrorCodeAllowlist() {
        for (code in listOf(null, -1L, 1L, 2L, 3L, 5L, 6L, 7L, 100L)) {
            val flow = attempt()
            assertEquals(WeChatSendAttempt.Decision.USE_LEGACY, flow.identityReply(12, "identity-1", code))
            assertTrue(flow.beginLegacy(12))
            assertFalse(flow.beginImage(12, "image-1"))
        }
    }

    @Test fun identityTimeoutOrTransportFailureCanUseLegacy() {
        val flow = attempt()
        assertEquals(WeChatSendAttempt.Decision.USE_LEGACY, flow.identityUnavailable(12, "identity-1"))
        assertTrue(flow.beginLegacy(12))
    }

    @Test fun lateIdentityApprovalAfterFallbackCannotSendNewImage() {
        val flow = attempt()
        flow.identityUnavailable(12, "identity-1")
        flow.beginLegacy(12)
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(12, "identity-1", 0))
        assertFalse(flow.beginImage(12, "image-1"))
    }

    @Test fun duplicateIdentityRejectionCannotSubmitLegacyTwice() {
        val flow = attempt()
        flow.identityReply(12, "identity-1", 2)
        assertTrue(flow.beginLegacy(12))
        repeat(5) {
            assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(12, "identity-1", 2))
            assertFalse(flow.beginLegacy(12))
        }
    }

    @Test fun duplicateIdentityApprovalCannotSubmitNewImageTwice() {
        val flow = attempt()
        flow.identityReply(12, "identity-1", 0)
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(12, "identity-1", 0))
        assertTrue(flow.beginImage(12, "image-1"))
        assertFalse(flow.beginImage(12, "image-2"))
    }

    @Test fun wrongIdentitySessionOrCommandCannotAdvanceRoute() {
        val flow = attempt()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(13, "identity-1", 2))
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(12, "other", 0))
        assertEquals(WeChatSendAttempt.State.IDENTITY_PENDING, flow.state)
    }

    @Test fun imageSuccessNeverFallsBack() {
        val flow = sending()
        assertEquals(WeChatSendAttempt.Decision.NEW_SUCCESS, flow.imageReply(12, "image-1", 0))
        assertEquals(WeChatSendAttempt.State.SUCCEEDED, flow.state)
        assertFalse(flow.beginLegacy(12))
    }

    @Test fun noImageErrorCodeCanTriggerAnotherSend() {
        for (code in listOf(null, -1L, 1L, 2L, 3L, 5L, 6L, 7L, 100L)) {
            val flow = sending()
            assertEquals(WeChatSendAttempt.Decision.STOP, flow.imageReply(12, "image-1", code))
            assertFalse(flow.beginLegacy(12))
            assertFalse(flow.beginImage(12, "image-2"))
        }
    }

    @Test fun imageTimeoutOrTransportFailureCannotUseLegacy() {
        val flow = sending()
        flow.imageUnconfirmed(12, "image-1")
        assertEquals(WeChatSendAttempt.State.IMAGE_UNCONFIRMED, flow.state)
        assertFalse(flow.beginLegacy(12))
        assertFalse(flow.beginImage(12, "image-2"))
    }

    @Test fun lateImageSuccessCanBeReportedWithoutResending() {
        val flow = sending()
        flow.imageUnconfirmed(12, "image-1")
        assertEquals(WeChatSendAttempt.Decision.NEW_SUCCESS, flow.imageReply(12, "image-1", 0))
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.imageReply(12, "image-1", 0))
    }

    @Test fun wrongImageSessionOrCommandCannotAdvanceRoute() {
        val flow = sending()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.imageReply(13, "image-1", 0))
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.imageReply(12, "other", 0))
        assertEquals(WeChatSendAttempt.State.IMAGE_PENDING, flow.state)
    }

    @Test fun cancelledIdentityCannotSendEitherRoute() {
        val flow = attempt()
        flow.cancel()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityReply(12, "identity-1", 0))
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityUnavailable(12, "identity-1"))
        assertFalse(flow.beginLegacy(12))
        assertFalse(flow.beginImage(12, "image-1"))
    }

    @Test fun cancelledPreparedRoutesCannotSend() {
        for (code in listOf(0L, 2L)) {
            val flow = attempt()
            flow.identityReply(12, "identity-1", code)
            flow.cancel()
            assertFalse(flow.beginLegacy(12))
            assertFalse(flow.beginImage(12, "image-1"))
        }
    }

    @Test fun cancelledImageCannotAcceptOldReply() {
        val flow = sending()
        flow.imageUnconfirmed(12, "image-1")
        flow.cancel()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.imageReply(12, "image-1", 0))
    }

    @Test fun wrongSessionCannotSubmitPreparedImageOrLegacy() {
        val approved = attempt()
        approved.identityReply(12, "identity-1", 0)
        assertFalse(approved.beginImage(13, "image-1"))
        val rejected = attempt()
        rejected.identityReply(12, "identity-1", 2)
        assertFalse(rejected.beginLegacy(13))
    }

    @Test fun synchronousIdentityApprovalIsNotOverriddenByTransportFailure() {
        val flow = sending()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.identityUnavailable(12, "identity-1"))
        assertEquals(WeChatSendAttempt.State.IMAGE_PENDING, flow.state)
    }

    @Test fun synchronousImageSuccessIsNotOverriddenByTimeout() {
        val flow = sending()
        flow.imageReply(12, "image-1", 0)
        flow.imageUnconfirmed(12, "image-1")
        flow.cancel()
        assertEquals(WeChatSendAttempt.State.SUCCEEDED, flow.state)
    }

    @Test fun attemptCannotBeRestarted() {
        val flow = attempt()
        assertEquals(WeChatSendAttempt.Decision.IGNORE, flow.begin("other"))
        assertEquals(WeChatSendAttempt.Decision.SEND_NEW, flow.identityReply(12, "identity-1", 0))
    }
}
