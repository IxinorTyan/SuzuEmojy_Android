package com.suzu.test.ime.sender

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageSendRouteTest {
    @Test fun wechatUsesNewTokenProtocolNotSogou() {
        assertEquals(ImageSendRoute.Route.WECHAT, ImageSendRoute.forPackage("com.tencent.mm"))
    }

    @Test fun qqAndTimUseSogouNotWechatOrSharing() {
        for (pkg in listOf("com.tencent.mobileqq", "com.tencent.tim")) {
            assertEquals(ImageSendRoute.Route.SOGOU, ImageSendRoute.forPackage(pkg))
        }
    }

    @Test fun allOtherPackagesUseDefaultPaste() {
        for (pkg in listOf("com.tencent.qqlite", "org.telegram.messenger", "com.example.editor", "com.tencent.mm.clone", "")) {
            assertEquals(ImageSendRoute.Route.PASTE, ImageSendRoute.forPackage(pkg))
        }
    }
}
