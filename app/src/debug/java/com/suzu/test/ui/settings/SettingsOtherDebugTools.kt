package com.suzu.test.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Toast
import com.suzu.test.accessibility.TestAccessibilityService
import com.suzu.test.databinding.SettingsOtherDebugToolsBinding

internal fun SettingsOtherActivity.installSettingsOtherDebugTools(parent: ViewGroup) {
    val debug = SettingsOtherDebugToolsBinding.inflate(layoutInflater, parent, true)
    debug.btnStartStandaloneSendTest.setOnClickListener {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            Toast.makeText(this, "授权后请返回，再点击开启测试悬浮窗", Toast.LENGTH_LONG).show()
            return@setOnClickListener
        }
        val service = TestAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "请先在设置中开启无障碍服务", Toast.LENGTH_LONG).show()
            return@setOnClickListener
        }
        try {
            service.showStandaloneSendTest()
            Toast.makeText(this, "已开启独立悬浮窗，请在 QQ 用自家 IME 和其他输入法分别测试", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "悬浮窗开启失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }
    debug.btnStopStandaloneSendTest.setOnClickListener {
        TestAccessibilityService.instance?.hideStandaloneSendTest()
    }
}
