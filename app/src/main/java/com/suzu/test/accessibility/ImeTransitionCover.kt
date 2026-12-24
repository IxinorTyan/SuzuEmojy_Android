package com.suzu.test.accessibility

import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.Picture
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.core.view.doOnPreDraw
import androidx.viewpager2.widget.ViewPager2
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.ImeHost
import com.suzu.test.ime.TestImageIME
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.theme.KeyboardWallpaper
import com.suzu.test.ime.theme.WallpaperDrawable
import com.suzu.test.ime.ui.KeyboardPanel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class ImeTransitionCover(private val service: TestAccessibilityService) {
    private val enterCurve = PathInterpolator(0.18f, 0f, 0.76f, 1f)
    private val fadeCurve = PathInterpolator(0.33f, 0f, 0.67f, 1f)
    private val wm = service.getSystemService(WindowManager::class.java)
    private var overlay: Surface? = null
    private var keyboard: KeyboardPanel? = null
    private var host: ImeHost? = null
    private var original: AccessibilityNodeInfo? = null
    private var pending: ImageItem? = null
    var onTransfer: (() -> Unit)? = null
    private var touching = false
    private var awaitingImeFrame = false

    // Record only our own view tree. No screen capture or third-party keyboard content.
    private inner class Surface : FrameLayout(service) {
        val fadeEnabled = KeyboardConfig.isSwitchFadeEnabled(service)
        private val baseColor = KeyboardTheme.current(service).gridBg

        init {
            setBackgroundColor(baseColor)
        }

        fun setWallpaper(frame: KeyboardWallpaper.Frame?) {
            if (frame == null) setBackgroundColor(baseColor)
            else background = WallpaperDrawable(frame, baseColor)
        }

        suspend fun enter() {
            // Let the wallpaper show from the first frames. A half-strength tint
            // softens the overlap without squaring the panel's fade-in.
            val tint = ColorDrawable(baseColor)
            foreground = tint
            val opaque = CompletableDeferred<Unit>()
            animate().alpha(1f).setInterpolator(enterCurve).setDuration(260L)
                .setUpdateListener { tint.alpha = ((1f - it.animatedFraction) * 128).toInt() }
                .withEndAction { opaque.complete(Unit) }.start()
            opaque.await()
            animate().setUpdateListener(null)
            foreground = null
        }

        @RequiresApi(30)
        fun retain(view: View) {
            if (!view.isLaidOut) return
            val picture = Picture()
            val canvas = picture.beginRecording(view.width, view.height)
            try { view.draw(canvas) } finally { picture.endRecording() }
            val snapshot = ImageView(service).apply { setImageBitmap(Bitmap.createBitmap(picture)) }
            addView(snapshot, view.width, view.height)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (alpha == 0f || keyboard == null) return true
            touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(event)
            return true
        }
    }

    suspend fun show(top: Int, target: ImeHost, entering: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (entering) {
                val size = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getSize(size)
                if (top in 1 until size.y) KeyboardConfig.rememberOriginalHeight(service, size.y - top)
            }
            return
        }
        val metrics = wm.currentWindowMetrics
        val bounds = metrics.bounds
        // The IME surface also contains the transparent space reserved for the drawer.
        val visibleTop = if (entering) top else TestImageIME.instance?.panelView?.let { root ->
            val location = IntArray(2)
            root.getLocationOnScreen(location)
            location[1]
        } ?: top
        val height = bounds.bottom - visibleTop
        val bottom = metrics.windowInsets.getInsets(
            WindowInsets.Type.navigationBars() or WindowInsets.Type.mandatorySystemGestures()
        ).bottom
        if (entering && height > bottom && height < bounds.height()) {
            KeyboardConfig.rememberOriginalHeight(service, height - bottom)
        }
        // Only the incoming handoff estimates height from another IME's window.
        // On return the measured Suzu panel can legitimately be taller than half the screen.
        if (height <= 0 || (entering && height > bounds.height() / 2)) return
        val params = LayoutParams(
            bounds.width(), height, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            setFitInsetsTypes(0)
            gravity = Gravity.BOTTOM
            title = "suzu_ime_transition"
            if (!entering) flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE
        }
        val view = Surface()
        if (entering) {
            val editor = withContext(Dispatchers.IO) { service.currentEditor(target) }
            original = editor
            host = target
            val panel = KeyboardPanel(service)
            keyboard = panel
            panel.onWallpaperChanged = view::setWallpaper
            panel.onTap = ::select
            panel.onExit = { service.cancelImeSwitch("面板退出") }
            val binding = panel.viewBinding
            params.height = binding.llTabHeaderBar.layoutParams.height +
                binding.flGridContainer.layoutParams.height + bottom
            view.addView(binding.root, FrameLayout.LayoutParams(-1, -2))
        } else {
            val ime = TestImageIME.instance ?: return
            view.setWallpaper(ime.wallpaper)
            view.retain(ime.panelView ?: return)
        }
        val firstPage = CompletableDeferred<Unit>()
        val checkPage = ViewTreeObserver.OnPreDrawListener {
            val panel = keyboard
            if (panel != null && panel.wallpaperReady &&
                panel.pagerAdapter.hasVisibleContent(panel.viewBinding.vpCategoryPager.currentItem)) {
                firstPage.complete(Unit)
            }
            true
        }
        if (entering) {
            view.alpha = 0f
            view.viewTreeObserver.addOnPreDrawListener(checkPage)
        }
        wm.addView(view, params)
        overlay = view
        if (entering) {
            withTimeoutOrNull(320L) { firstPage.await() }
            view.viewTreeObserver.removeOnPreDrawListener(checkPage)
            if (view.fadeEnabled) view.enter() else view.alpha = 1f
        }
        val drawn = CompletableDeferred<Unit>()
        view.afterFrame { drawn.complete(Unit) }
        withTimeoutOrNull(64L) { drawn.await() }
    }

    private fun View.afterFrame(action: () -> Unit) {
        doOnPreDraw {
            if (Build.VERSION.SDK_INT >= 29 && isHardwareAccelerated) {
                viewTreeObserver.registerFrameCommitCallback { action() }
            } else {
                postOnAnimation { action() }
            }
        }
        invalidate()
    }

    fun claimPanel(pkg: String?): KeyboardPanel? =
        keyboard?.takeIf { pkg != null && pkg == host?.packageName && onTransfer == null }

    fun select(item: ImageItem) {
        if (original != null && pending == null) pending = item
    }

    fun tryReveal(): Boolean {
        val view = overlay ?: return true
        if (host != null && keyboard == null) return !awaitingImeFrame
        val pager = keyboard?.viewBinding?.vpCategoryPager
        // Removing the panel from this window stops ViewPager2 mid-snap.
        if (touching || (pager != null && pager.scrollState != ViewPager2.SCROLL_STATE_IDLE)) return false
        val returning = host == null
        val params = view.layoutParams as LayoutParams
        if (keyboard != null) {
            params.flags = params.flags or LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(view, params)
        }
        if (Build.VERSION.SDK_INT >= 30) keyboard?.let { view.retain(it.viewBinding.root) }
        attachToIme()
        val target = host
        val item = pending
        pending = null
        if (item != null && target != null && original != null && original == service.currentEditor(target)) {
            TestImageIME.instance?.sendFromHandoff(item, target.packageName)
        }
        if (returning) {
            if (view.fadeEnabled) {
                view.animate().alpha(0f).setInterpolator(fadeCurve).setDuration(140L)
                    .withEndAction { if (overlay === view) hide() }.start()
            } else {
                hide()
            }
        } else {
            // The system may still be translating the new IME surface after its
            // first commit. Keep only the non-touchable snapshot until it settles.
            TestImageIME.instance?.panelView?.let { panel ->
                awaitingImeFrame = true
                panel.afterFrame {
                    if (overlay === view) {
                        awaitingImeFrame = false
                        view.postDelayed({ if (overlay === view) hide() }, 170L)
                    }
                }
            }
        }
        return !awaitingImeFrame
    }

    private fun attachToIme() {
        val panel = keyboard ?: return
        keyboard = null
        val root = panel.viewBinding.root
        overlay?.removeView(root)
        val attach = onTransfer
        onTransfer = null
        if (attach == null) panel.destroy() else attach()
    }

    fun hide() {
        // The coordinator owns cancellation and the handoff deadline.
        awaitingImeFrame = false
        touching = false
        pending = null
        host = null
        original = null
        attachToIme()
        val view = overlay ?: return
        overlay = null
        view.animate().cancel()
        wm.removeViewImmediate(view)
    }
}
