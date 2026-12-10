package com.suzu.test.ui.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.suzu.test.share.ShareApp
import com.suzu.test.share.SharePreferences
import com.suzu.test.share.ShareTargets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DefaultShareAppsActivity : AppWhitelistActivity() {
    override val pageTitle = "默认分享应用"
    override val pageSubtitle = "选择常用分享应用"
    override val explanation = "修改立即保存；只选一个时直接拉起，选择多个时显示应用选择面板。全部关闭时使用系统分享面板。"
    override val emptyHint = "未发现支持图片分享的目标应用"
    override val switchDescription = "设为常用分享应用"
    override val excludeSelf = true
    override fun queryIntent() = Intent(Intent.ACTION_SEND).setType("image/*")
    override fun queryActivities() = ShareTargets.queryActivities(this)
    override fun selectedPackages() = SharePreferences.targets(this).mapTo(linkedSetOf()) { it.packageName }

    override fun saveSelection(packageName: String, enabled: Boolean) {
        val apps = SharePreferences.targets(this).filter { it.packageName != packageName }
        if (!enabled) SharePreferences.setTargets(this, apps)
    }

    override fun requestSelectionChange(packageName: String, enabled: Boolean, complete: (Boolean) -> Unit) {
        if (!enabled) {
            saveSelection(packageName, false)
            complete(false)
            return
        }
        lifecycleScope.launch {
            val (app, options, preferred) = withContext(Dispatchers.IO) {
                val info = packageManager.getApplicationInfo(packageName, 0)
                val previous = SharePreferences.targets(this@DefaultShareAppsActivity)
                    .firstOrNull { it.packageName == packageName }
                val app = ShareApp(packageName, info.loadLabel(packageManager).toString(), previous?.activityName)
                val options = ShareTargets.configurationOptions(this@DefaultShareAppsActivity, packageName)
                val saved = options.firstOrNull { it.activityInfo.name == app.activityName }
                val default = packageManager.resolveActivity(
                    queryIntent().setPackage(packageName), PackageManager.MATCH_DEFAULT_ONLY
                )
                Triple(app, options, saved?.activityInfo?.name
                    ?: ShareTargets.selectComponent(packageName, options, default)?.className)
            }
            fun select(activityName: String) {
                val apps = SharePreferences.targets(this@DefaultShareAppsActivity)
                    .filter { it.packageName != packageName } + app.copy(activityName = activityName)
                SharePreferences.setTargets(this@DefaultShareAppsActivity, apps)
                complete(true)
            }
            when {
                preferred != null -> select(preferred)
                options.isEmpty() -> {
                    Toast.makeText(this@DefaultShareAppsActivity, "${app.label}当前无法接收图片", Toast.LENGTH_SHORT).show()
                    complete(false)
                }
                else -> MaterialAlertDialogBuilder(this@DefaultShareAppsActivity)
                    .setTitle("${app.label}分享入口")
                    .setItems(options.map { it.loadLabel(packageManager).toString() }.toTypedArray()) { _, which ->
                        select(options[which].activityInfo.name)
                    }
                    .setNegativeButton("取消") { _, _ -> complete(false) }
                    .setOnCancelListener { complete(false) }
                    .show()
            }
        }
    }
}
