package com.suzu.test.share

import android.content.Context
import android.content.Intent

object SharePreferences {
    private fun preferences(context: Context) =
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    fun useSingleFrameGif(context: Context): Boolean =
        preferences(context).getBoolean("share_single_frame_gif", true)

    fun toggleFormat(context: Context): Boolean {
        val enabled = !useSingleFrameGif(context)
        preferences(context).edit().putBoolean("share_single_frame_gif", enabled).apply()
        return enabled
    }

    fun targetPackage(context: Context): String? =
        preferences(context).getString("default_share_package", null)

    fun targetLabel(context: Context): String =
        preferences(context).getString("default_share_label", null) ?: "每次选择"

    fun setTarget(context: Context, packageName: String?, label: String?) {
        preferences(context).edit()
            .putString("default_share_package", packageName)
            .putString("default_share_label", label)
            .apply()
    }

    fun launchIntent(context: Context, shareIntent: Intent): Intent {
        val target = targetPackage(context)
        return if (target == null) {
            Intent.createChooser(shareIntent, "分享图片")
        } else {
            Intent(shareIntent).setPackage(target)
        }
    }
}
