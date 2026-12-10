package com.suzu.test.ime.sender

import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Modifier

/** Reflection without initialization: ARM64 libraries must not load in the desktop JVM. */
class WeChatNativeJniSurfaceTest {
    private fun type(name: String) = Class.forName(name, false, javaClass.classLoader)

    @Test fun businessRuntimeHasExpectedRegisteredNativeSignatures() {
        val api = type("com.tencent.wetap.business.WetapBusinessApi")
        val methods = api.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(28, methods.size)
        assertTrue(methods.all { Modifier.isStatic(it.modifiers) })
        val tasks = methods.filter { it.name == "net_start_task" }
        assertEquals(2, tasks.size)
        assertEquals(setOf(3, 4), tasks.map { it.parameterCount }.toSet())
        val initialize = methods.single { it.name == "initialize" }
        assertEquals("com.tencent.wetap.business.BusinessInitInfo", initialize.parameterTypes.single().name)
    }
    @Test fun callbackEntryPointsAreStaticAndHaveUnchangedJniNames() {
        val methods = type("com.tencent.wetap.business.WetapBusinessApi").declaredMethods
        for (name in listOf("onInitEvent", "onTaskEvent", "onGetSvrTimeStampEnd", "onReceiveNotify",
                "onReportDBBrokenCheckTriggered", "onSocketReady", "onSwitchSvrEnd", "onUploadLogCallBack", "onWsConnectionStatusUpdate")) {
            assertTrue(Modifier.isStatic(methods.single { it.name == name }.modifiers))
        }
        assertArrayEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType),
            methods.single { it.name == "onInitEvent" }.parameterTypes)
    }
    @Test fun nativeFieldsHaveExactTypesAndNames() {
        val init = type("com.tencent.wetap.business.BusinessInitInfo")
        assertEquals(String::class.java, init.getField("uin").type)
        assertEquals(Boolean::class.javaPrimitiveType, init.getField("needGetUin").type)
        assertEquals("com.tencent.wetap.business.BusinessBaseMsg", init.getField("platformBaseMsg").type.name)
        val base = type("com.tencent.wetap.business.BusinessBaseMsg")
        assertEquals(Int::class.javaPrimitiveType, base.getField("packageType").type)
        for (name in listOf("appVer", "channelId", "device", "deviceCode", "systemVersion")) {
            assertEquals(String::class.java, base.getField(name).type)
        }
    }
}
