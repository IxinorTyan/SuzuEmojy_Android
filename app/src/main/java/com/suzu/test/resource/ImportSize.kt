package com.suzu.test.resource

import android.content.Context
import com.suzu.test.resource.clean.ResourceCleaner

internal object ImportSize {
    private const val KEY = "import_max_side"
    private fun preferences(context: Context) = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    fun read(context: Context) = preferences(context).getInt(KEY, ResourceCleaner.MAX_SIDE)
    fun save(context: Context, side: Int) {
        require(side in 1..ResourceCleaner.MAX_SIDE)
        preferences(context).edit().putInt(KEY, side).apply()
    }
}
