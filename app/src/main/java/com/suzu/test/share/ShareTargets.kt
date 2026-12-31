package com.suzu.test.share

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri

internal object ShareTargets {
    fun imageIntent(uri: Uri, mimeType: String, clipLabel: String) = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(clipLabel, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun friendsActivity(packageName: String): String? = when (packageName) {
        "com.tencent.mm" -> "com.tencent.mm.ui.tools.ShareImgUI"
        "com.tencent.mobileqq" -> "com.tencent.mobileqq.activity.JumpActivity"
        "com.tencent.qqlite" -> "com.tencent.qqlite.activity.JumpActivity"
        else -> null
    }

    // TIM must resolve ACTION_SEND itself: explicitly launching JumpActivity opens the wrong card.
    fun forwardingIntent(pm: PackageManager, shareIntent: Intent, packageName: String): Intent {
        val preferred = friendsActivity(packageName)
        if (preferred != null) {
            val direct = Intent(shareIntent).setClassName(packageName, preferred)
            if (direct.resolveActivity(pm) != null) return direct
        }
        return Intent(shareIntent).setPackage(packageName)
    }

    fun queryActivities(context: Context): List<ResolveInfo> =
        listOf("image/*", "image/gif").flatMap { mimeType ->
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_SEND).apply { type = mimeType },
                PackageManager.MATCH_DEFAULT_ONLY
            )
        }.filter { it.activityInfo.exported && it.activityInfo.packageName != context.packageName }

    fun queryApps(context: Context): List<ShareApp> = queryActivities(context)
            .distinctBy { it.activityInfo.packageName }
            .map {
                val info = it.activityInfo.applicationInfo
                ShareApp(info.packageName, info.loadLabel(context.packageManager).toString())
            }.sortedBy { it.label.lowercase() }

    fun configurationOptions(context: Context, packageName: String): List<ResolveInfo> =
        listOf("image/*", "image/gif", "image/png", "image/jpeg", "image/webp").flatMap { mimeType ->
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_SEND).setType(mimeType).setPackage(packageName),
                PackageManager.MATCH_DEFAULT_ONLY
            )
        }.filter { it.activityInfo.exported }.distinctBy { it.activityInfo.name }

    fun resolve(context: Context, shareIntent: Intent, app: ShareApp): ComponentName? {
        val intent = Intent(shareIntent).setComponent(null).setPackage(app.packageName)
        val pm = context.packageManager
        val candidates = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.exported }
        if (app.activityName != null) {
            return candidates.firstOrNull { it.activityInfo.name == app.activityName }
                ?.let { ComponentName(app.packageName, it.activityInfo.name) }
        }
        val default = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return selectComponent(app.packageName, candidates, default)
    }

    // Select a concrete activity so Android never expands one app into several cards.
    internal fun selectComponent(
        packageName: String,
        candidates: List<ResolveInfo>,
        default: ResolveInfo?
    ): ComponentName? {
        val components = candidates.map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }.distinct()
        val preferred = when (packageName) {
            "org.telegram.messenger", "org.telegram.messenger.web" -> "org.telegram.ui.LaunchActivity"
            else -> friendsActivity(packageName)
        }
        components.firstOrNull { it.className == preferred }?.let { return it }
        val defaultComponent = default?.activityInfo?.let { ComponentName(it.packageName, it.name) }
        return components.firstOrNull { it == defaultComponent } ?: components.singleOrNull()
    }

    fun targetedIntent(context: Context, shareIntent: Intent, app: ShareApp): Intent {
        val component = resolve(context, shareIntent, app)
            ?: throw ActivityNotFoundException("${app.label}无法使用已选分享入口，请在默认分享应用中重新选择")
        return Intent(shareIntent).setPackage(app.packageName).setComponent(component)
    }
}
