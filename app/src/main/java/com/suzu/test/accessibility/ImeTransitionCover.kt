package com.suzu.test.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.core.view.doOnPreDraw
import com.suzu.test.ime.theme.KeyboardTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Draw only Suzu's own background while Android has neither IME surface attached. */
internal class ImeTransitionCover(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { hide() }
    private var panel: View? = null

    suspend fun show(top: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val bounds = wm.currentWindowMetrics.bounds
        val height = bounds.bottom - top
        if (height <= 0 || height > bounds.height() / 2) return
        val params = LayoutParams(
            bounds.width(), height, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply {
            setFitInsetsTypes(0)
            gravity = Gravity.BOTTOM
            title = "suzu_ime_transition"
        }
        val view = View(service).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setBackgroundColor(KeyboardTheme.current(service).gridBg)
        }
        val drawn = CompletableDeferred<Unit>()
        view.doOnPreDraw {
            if (view.isHardwareAccelerated) {
                view.viewTreeObserver.registerFrameCommitCallback { drawn.complete(Unit) }
            } else {
                view.postOnAnimation { drawn.complete(Unit) }
            }
        }
        wm.addView(view, params)
        panel = view
        handler.postDelayed(expire, 700L)
        withTimeoutOrNull(64L) { drawn.await() }
    }

    fun reveal(recovered: Boolean) {
        val view = panel ?: return
        // A re-focused editor reports visibility at the start of the IME slide-in.
        view.animate().alpha(0f).setStartDelay(if (recovered) 135L else 0L)
            .setDuration(75L).withEndAction { if (panel === view) hide() }.start()
    }

    fun hide() {
        val view = panel ?: return
        handler.removeCallbacks(expire)
        panel = null
        view.animate().cancel()
        wm.removeViewImmediate(view)
    }
}
