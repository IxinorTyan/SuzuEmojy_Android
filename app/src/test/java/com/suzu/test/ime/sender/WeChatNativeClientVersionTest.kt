package com.suzu.test.ime.sender

import org.junit.Assert.assertEquals
import org.junit.Test

class WeChatNativeClientVersionTest {
    @Test fun experimentSuffixIsNotSentAsNativeNumericVersion() {
        assertEquals("1.8.4.100034", WeChatNativeClientVersion.wireVersion("1.8.4-wx-probe.6", 100034))
    }

    @Test fun preservesSuzuVersionInsteadOfClaimingOfficialRuntimeVersion() {
        assertEquals("1.9.0.100050", WeChatNativeClientVersion.wireVersion("1.9.0", 100050))
    }

    @Test fun v7UsesItsOwnBuildCodeWithoutDisplaySuffix() {
        assertEquals("1.8.4.100035", WeChatNativeClientVersion.wireVersion("1.8.4-wx-probe.7", 100035))
    }
}
