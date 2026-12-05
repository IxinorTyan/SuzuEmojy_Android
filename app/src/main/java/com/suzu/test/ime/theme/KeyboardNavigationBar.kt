package com.suzu.test.ime.theme

import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.updatePadding
import kotlin.math.abs

internal object KeyboardNavigationBar {
    fun prepare(window: Window) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    fun keepControlsAboveNavigation(root: View) {
        val padding = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            // The IME decor already fits the navigation bar on standard layouts.
            // Only reserve the part still delivered to our view, e.g. an overlaying gesture area.
            val bottom = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.mandatorySystemGestures()
            ).bottom
            view.updatePadding(bottom = padding + bottom)
            insets
        }
        root.doOnAttach { ViewCompat.requestApplyInsets(it) }
    }

    fun apply(window: Window, theme: KeyboardTheme, wallpaper: KeyboardWallpaper.Frame?, width: Int, height: Int) {
        val color = if (wallpaper == null || width == 0 || height == 0) theme.gridBg
            else wallpaperBottomColor(wallpaper, theme.gridBg, width, height)
        window.navigationBarColor = color
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars =
            ColorUtils.calculateContrast(Color.BLACK, color) > ColorUtils.calculateContrast(Color.WHITE, color)
    }

    private fun wallpaperBottomColor(frame: KeyboardWallpaper.Frame, baseColor: Int, width: Int, height: Int): Int {
        val bitmap = frame.bitmap
        // Match the bottom edge of the same center crop used by WallpaperDrawable.
        val scale = maxOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val y = ((bitmap.height + height / scale) / 2 - .5f).toInt().coerceIn(0, bitmap.height - 1)
        val start = (bitmap.width - width / scale) / 2
        val sampleWidth = width / scale / 16
        val brightness = ColorUtils.setAlphaComponent(
            if (frame.brightness < 0) Color.BLACK else Color.WHITE,
            abs(frame.brightness) * 255 / KeyboardWallpaper.MAX_BRIGHTNESS
        )
        var red = 0
        var green = 0
        var blue = 0
        repeat(16) { index ->
            val x = (start + (index + .5f) * sampleWidth).toInt().coerceIn(0, bitmap.width - 1)
            val pixel = ColorUtils.compositeColors(brightness, ColorUtils.compositeColors(bitmap.getPixel(x, y), baseColor))
            red += Color.red(pixel)
            green += Color.green(pixel)
            blue += Color.blue(pixel)
        }
        return Color.rgb(red / 16, green / 16, blue / 16)
    }
}
