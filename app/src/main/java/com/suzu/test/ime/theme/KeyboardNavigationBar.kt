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
import androidx.core.view.doOnDetach
import androidx.core.view.updatePadding
import android.view.ViewTreeObserver

internal class KeyboardNavigationBar(private val window: Window) {
    private val decor = window.decorView
    private val originalBackground = decor.background
    private val insetsController = WindowCompat.getInsetsController(window, decor)
    private val rootLocation = IntArray(2)
    private val decorLocation = IntArray(2)
    private var root: View? = null
    private var baseColor = Color.BLACK
    private var wallpaperFrame: KeyboardWallpaper.Frame? = null
    private var wallpaperDrawable: WallpaperDrawable? = null

    init {
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    fun bind(root: View) {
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
        trackWallpaperBounds(root)
    }

    // While the panel belongs to the cover, only track the wallpaper bounds.
    // Insets belong to the panel itself, never to its temporary container.
    fun trackWallpaperBounds(root: View) {
        this.root = root
        root.doOnAttach {
            val observer = root.viewTreeObserver
            val onLayout = ViewTreeObserver.OnGlobalLayoutListener {
                if (this.root === root) layoutWallpaper()
            }
            observer.addOnGlobalLayoutListener(onLayout)
            root.doOnDetach {
                if (observer.isAlive) observer.removeOnGlobalLayoutListener(onLayout)
            }
            ViewCompat.requestApplyInsets(root)
        }
    }

    fun apply(theme: KeyboardTheme, wallpaper: KeyboardWallpaper.Frame?) {
        if (baseColor != theme.gridBg || wallpaperFrame != wallpaper) {
            val drawable = wallpaper?.let { WallpaperDrawable(it, theme.gridBg) }
            if (drawable != null || wallpaperDrawable != null) {
                // Paint one image in the IME window itself, including the strip
                // that the decor reserves for Android's navigation controls.
                window.setBackgroundDrawable(drawable ?: originalBackground)
            }
            baseColor = theme.gridBg
            wallpaperFrame = wallpaper
            wallpaperDrawable = drawable
        }
        window.navigationBarColor = if (wallpaperDrawable == null) baseColor else Color.TRANSPARENT
        layoutWallpaper()
    }

    private fun layoutWallpaper() {
        val drawable = wallpaperDrawable
        val keyboard = root
        val iconBackground = if (drawable != null && keyboard?.isLaidOut == true) {
            keyboard.getLocationInWindow(rootLocation)
            decor.getLocationInWindow(decorLocation)
            drawable.setDrawingTop(rootLocation[1] - decorLocation[1])
            drawable.setBounds(0, 0, decor.width, decor.height)
            val navHeight = ViewCompat.getRootWindowInsets(decor)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            drawable.sampleRow(decor.height - (navHeight / 2f).coerceAtLeast(.5f))
        } else {
            baseColor
        }
        val darkIcons = ColorUtils.calculateContrast(Color.BLACK, iconBackground) >
            ColorUtils.calculateContrast(Color.WHITE, iconBackground)
        if (insetsController.isAppearanceLightNavigationBars != darkIcons) {
            insetsController.isAppearanceLightNavigationBars = darkIcons
        }
    }
}
