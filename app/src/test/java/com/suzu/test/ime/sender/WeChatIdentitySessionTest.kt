package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test

class WeChatIdentitySessionTest {
    private fun started(): WeChatIdentitySession = WeChatIdentitySession().apply {
        start(1, WeChatProbeProtocol.TARGET)
        assertTrue(begin(1, "request-1"))
    }

    @Test fun capturesOwnMatchingIdentityReplyEvenWhenCodeIsTwo() {
        val state = started()
        assertTrue(state.receive(1, "request-1", 2, "our-identifier"))
        assertEquals("our-identifier", state.readIdentifier(1))
        assertEquals(WeChatIdentitySession.Stage.RECEIVED, state.stage)
        assertEquals(2L, state.replyCode)
    }

    @Test fun summaryNeverExportsRawIdentifier() {
        val state = started()
        state.receive(1, "request-1", 2, "our-private-identifier")
        assertFalse(state.summary().contains("our-private-identifier"))
        assertTrue(state.summary().contains("length=22"))
        assertTrue(state.summary().contains("不是令牌，后续认证另见令牌阶段"))
    }

    @Test fun anotherSessionCannotReadOrReplaceIdentifier() {
        val state = started()
        assertFalse(state.receive(2, "request-1", 2, "wrong-session"))
        assertNull(state.readIdentifier(2))
        assertNull(state.readIdentifier(1))
    }

    @Test fun wrongCommandCannotPopulateIdentifier() {
        val state = started()
        assertFalse(state.receive(1, "other-command", 2, "wrong-command"))
        assertNull(state.readIdentifier(1))
    }

    @Test fun newSessionDropsPreviousIdentifierAndPendingReply() {
        val state = started()
        state.receive(1, "request-1", 2, "old-identifier")
        state.start(2, WeChatProbeProtocol.TARGET)
        assertNull(state.readIdentifier(1))
        assertNull(state.readIdentifier(2))
        assertFalse(state.receive(1, "request-1", 2, "late-reply"))
        assertEquals(WeChatIdentitySession.Stage.READY, state.stage)
    }

    @Test fun leavingWeChatDiscardsIdentifier() {
        val state = started()
        state.receive(1, "request-1", 2, "old-identifier")
        state.start(2, "com.example.editor")
        assertEquals(WeChatIdentitySession.Stage.INACTIVE, state.stage)
        assertNull(state.readIdentifier(1))
        assertFalse(state.begin(2, "new-command"))
    }

    @Test fun finishingOrDestroyingSessionDropsIdentifier() {
        val state = started()
        state.receive(1, "request-1", 2, "old-identifier")
        state.clear()
        assertNull(state.readIdentifier(1))
        assertEquals(WeChatIdentitySession.Stage.INACTIVE, state.stage)
    }

    @Test fun latestExplicitRequestReplacesEarlierRequest() {
        val state = started()
        state.begin(1, "request-2")
        assertFalse(state.receive(1, "request-1", 2, "out-of-order"))
        assertTrue(state.receive(1, "request-2", 2, "latest"))
        assertEquals("latest", state.readIdentifier(1))
    }

    @Test fun duplicateReplyCannotReplaceCapturedIdentifier() {
        val state = started()
        state.receive(1, "request-1", 2, "first")
        assertFalse(state.receive(1, "request-1", 2, "duplicate"))
        assertEquals("first", state.readIdentifier(1))
    }

    @Test fun emptyOrNonStringReplyDoesNotBecomeIdentifier() {
        for (value in listOf(null, "", 123L)) {
            val state = started()
            state.receive(1, "request-1", 2, value)
            assertNull(state.readIdentifier(1))
            assertEquals(WeChatIdentitySession.Stage.NO_IDENTIFIER, state.stage)
        }
    }

    @Test fun missingErrorCodeIsRecordedWithoutClaimingAuthentication() {
        val state = started()
        state.receive(1, "request-1", null, null)
        assertEquals(WeChatIdentitySession.Stage.MISSING_CODE, state.stage)
    }

    @Test fun timeoutCanAcceptLateMatchingReplyButNotOlderRequests() {
        val state = started()
        assertTrue(state.timeout(1, "request-1"))
        assertEquals(WeChatIdentitySession.Stage.TIMED_OUT, state.stage)
        assertTrue(state.receive(1, "request-1", 2, "late-matching"))
        assertEquals("late-matching", state.readIdentifier(1))
        assertFalse(state.timeout(1, "request-1"))
    }

    @Test fun failedSubmissionDoesNotAcceptReplyAsCapturedIdentity() {
        val state = started()
        assertTrue(state.fail(1, "request-1"))
        assertFalse(state.receive(1, "request-1", 2, "unexpected"))
        assertNull(state.readIdentifier(1))
    }
}
