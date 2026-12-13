package com.suzu.test.accessibility

import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.Picture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.core.view.doOnPreDraw
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.ImeHost
import com.suzu.test.ime.TestImageIME
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.ui.KeyboardPanel
import com.suzu.test.ime.ui.preview.ImagePreviewPopup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class ImeTransitionCover(private val service: TestAccessibilityService) {
    private val enterCurve = PathInterpolator(0.16f, 0f, 0.12f, 1f)
    private val exitCurve = PathInterpolator(0.32f, 0f, 0.65f, 1f)
    private val wm = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { hide() }
    private var overlay: FrameLayout? = null
    private var keyboard: KeyboardPanel? = null
    private var host: ImeHost? = null
    private var original: AccessibilityNodeInfo? = null
    private var pending: ImageItem? = null
    var onTransfer: (() -> Unit)? = null
    private var touching = false
    private var ready = false
    private var preview: ImagePreviewPopup? = null
    private var browserWallpaper: Job? = null
    var browsing: ImeHost? = null
        private set

    fun toggleCategories() {
        keyboard?.viewBinding?.btnTabDropdown?.performClick()
    }

    fun closeBrowser(animate: Boolean) {
        if (browsing == null) return
        browsing = null
        preview?.dismiss()
        keyboard?.tabBar?.saveNavigationState()
        val view = overlay
        if (animate && view != null && view.alpha > 0f) {
            keyboard?.onTap = {}
            view.animate().alpha(0f).translationY(8f * view.resources.displayMetrics.density)
                .setInterpolator(exitCurve).setDuration(115L)
                .withEndAction { if (overlay === view) hide() }.start()
        } else hide()
    }

    // Record only our own view tree. No screen capture or third-party keyboard content.
    @RequiresApi(30)
    private inner class Surface : FrameLayout(service) {
        private var frame: Bitmap? = null
        fun retain(view: View) {
            if (!view.isLaidOut) return
            val picture = Picture()
            val canvas = picture.beginRecording(view.width, view.height)
            try { view.draw(canvas) } finally { picture.endRecording() }
            frame = Bitmap.createBitmap(picture)
            invalidate()
        }

        override fun dispatchDraw(canvas: Canvas) {
            frame?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            super.dispatchDraw(canvas)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (alpha == 0f || keyboard == null) return true
            touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(event)
            if (!touching && ready) post { if (this@ImeTransitionCover.overlay === this) transfer() }
            return true
        }
    }

    suspend fun show(top: Int, target: ImeHost, entering: Boolean, browse: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (entering && host == target && pending != null && keyboard != null) {
            handler.postDelayed(expire, 950L)
            return
        }
        if (overlay != null) hide()
        val bounds = wm.currentWindowMetrics.bounds
        val height = bounds.bottom - top
        if (height <= 0 || height > bounds.height() / 2) return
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
        val view = Surface().apply {
            setBackgroundColor(KeyboardTheme.current(service).gridBg)
        }
        if (entering) {
            if (browse) browsing = target
            else original = withContext(Dispatchers.IO) { service.currentEditor(target) }
            host = target
            val panel = KeyboardPanel(service)
            keyboard = panel
            if (browse) {
                browserWallpaper = panel.bindBrowserWallpaper(view)
                val popup = ImagePreviewPopup(service)
                preview = popup
                panel.onPreview = { item, anchor -> popup.show(anchor, item) }
                panel.onScroll = { popup.dismiss() }
                panel.onTap = { item ->
                    if (browsing == target && pending == null) {
                        popup.dismiss()
                        service.selectFromBrowser(target, item)
                    }
                }
                panel.onExit = { service.dismissBrowser() }
            } else {
                panel.onTap = ::select
                panel.onExit = { service.cancelImeSwitch("面板退出") }
            }
            view.addView(panel.viewBinding.root, FrameLayout.LayoutParams(-1, -2))
        } else {
            val source = TestImageIME.instance?.panelView ?: return
            view.retain(source)
        }
        val firstPage = CompletableDeferred<Unit>()
        val checkPage = ViewTreeObserver.OnPreDrawListener {
            val panel = keyboard
            if (panel != null && panel.pagerAdapter.hasVisibleContent(panel.viewBinding.vpCategoryPager.currentItem)) {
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
        if (browse) service.raisePanelGestures()
        if (entering) {
            withTimeoutOrNull(320L) { firstPage.await() }
            view.viewTreeObserver.removeOnPreDrawListener(checkPage)
            // Keep the backing opaque when Android drops the outgoing IME surface.
            val content = view.getChildAt(0)
            content.translationY = 10f * view.resources.displayMetrics.density
            content.alpha = 0.35f
            view.alpha = 1f
            content.animate().translationY(0f).alpha(1f)
                .setInterpolator(enterCurve).setDuration(150L).start()
        }
        val drawn = CompletableDeferred<Unit>()
        view.doOnPreDraw {
            if (view.isHardwareAccelerated) {
                view.viewTreeObserver.registerFrameCommitCallback { drawn.complete(Unit) }
            } else {
                view.postOnAnimation { drawn.complete(Unit) }
            }
        }
        view.invalidate()
        if (browse) return
        handler.postDelayed(expire, 950L)
        withTimeoutOrNull(64L) { drawn.await() }
    }

    fun beginDelivery(target: ImeHost, editor: AccessibilityNodeInfo?, item: ImageItem): Boolean {
        if (browsing != target || keyboard == null) return false
        browserWallpaper?.cancel()
        browserWallpaper = null
        browsing = null
        original = editor
        pending = item
        keyboard?.onExit = { service.cancelImeSwitch("面板退出") }
        return true
    }

    fun claimPanel(pkg: String?): KeyboardPanel? =
        keyboard?.takeIf { browsing == null && pkg != null && pkg == host?.packageName && onTransfer == null }

    fun select(item: ImageItem) {
        if (original != null && pending == null) pending = item
    }

    fun reveal(recovered: Boolean) {
        val view = overlay ?: return
        // The IME can report visibility before the host finishes its inset animation.
        val settleMs = when {
            !recovered -> 0L
            keyboard != null -> 205L
            else -> 135L
        }
        view.postDelayed({
            if (overlay === view) {
                ready = true
                if (!touching) transfer()
            }
        }, settleMs)
    }

    private fun transfer() {
        val view = overlay ?: return
        if (!ready) return
        ready = false
        val returning = host == null
        val params = view.layoutParams as LayoutParams
        if (keyboard != null) {
            params.flags = params.flags or LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(view, params)
        }
        if (Build.VERSION.SDK_INT >= 30) keyboard?.let { (view as Surface).retain(it.viewBinding.root) }
        attachToIme()
        val target = host
        val item = pending
        pending = null
        if (item != null && target != null && service.captureInputTarget(target) == target &&
            original == service.currentEditor(target)) {
            TestImageIME.instance?.sendFromHandoff(item, target.packageName)
        }
        val fade = view.animate().alpha(0f)
        if (returning) {
            fade.translationY(8f * view.resources.displayMetrics.density)
                .setInterpolator(exitCurve).setDuration(115L)
        } else {
            // The same grid is already visible underneath. Don't animate it twice.
            fade.setStartDelay(16L).setDuration(65L)
        }
        fade.withEndAction { if (overlay === view) hide() }.start()
    }

    private fun attachToIme() {
        val panel = keyboard ?: return
        keyboard = null
        val root = panel.viewBinding.root
        root.animate().cancel()
        root.translationY = 0f
        root.alpha = 1f
        overlay?.removeView(root)
        val attach = onTransfer
        onTransfer = null
        if (attach == null) panel.destroy() else attach()
    }

    fun hide() {
        browserWallpaper?.cancel()
        browserWallpaper = null
        browsing = null
        preview?.dismiss()
        preview = null
        handler.removeCallbacks(expire)
        ready = false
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
