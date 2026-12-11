package com.suzu.test.share

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

data class ShareApp(val packageName: String, val label: String, val activityName: String? = null)

object SharePreferences {
    private fun preferences(context: Context) =
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    fun useSingleFrameGif(context: Context): Boolean =
        preferences(context).getBoolean("share_single_frame_gif", false)

    fun toggleFormat(context: Context): Boolean {
        val enabled = !useSingleFrameGif(context)
        preferences(context).edit().putBoolean("share_single_frame_gif", enabled).apply()
        return enabled
    }

    fun targets(context: Context): List<ShareApp> {
        val prefs = preferences(context)
        val saved = prefs.getString("default_share_apps", null)
        if (saved != null) {
            val array = JSONArray(saved)
            return (0 until array.length()).map { index ->
                val app = array.getJSONObject(index)
                ShareApp(app.getString("package"), app.getString("label"),
                    app.optString("activity").takeIf { it.isNotEmpty() })
            }
        }
        val legacyPackage = prefs.getString("default_share_package", null) ?: return emptyList()
        return listOf(ShareApp(legacyPackage, prefs.getString("default_share_label", null) ?: legacyPackage))
    }

    fun targetLabel(context: Context): String =
        targets(context).takeIf { it.isNotEmpty() }?.joinToString("、") { it.label } ?: "每次选择"

    fun setTargets(context: Context, apps: List<ShareApp>) {
        val array = JSONArray()
        apps.distinctBy { it.packageName }.forEach { app ->
            array.put(JSONObject().put("package", app.packageName).put("label", app.label)
                .put("activity", app.activityName))
        }
        preferences(context).edit()
            .putString("default_share_apps", array.toString())
            .remove("default_share_package")
            .remove("default_share_label")
            .apply()
    }

    fun launchIntent(context: Context, shareIntent: Intent): Intent {
        val apps = targets(context)
        return when (apps.size) {
            0 -> Intent.createChooser(shareIntent, "分享图片")
            1 -> ShareTargets.targetedIntent(context, shareIntent, apps.single())
            else -> Intent(context, ShareTargetActivity::class.java).apply {
                putExtra(Intent.EXTRA_INTENT, shareIntent)
                clipData = shareIntent.clipData
                flags = shareIntent.flags
            }
        }
    }
}
