package com.suzu.test.ime.theme

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils
import kotlin.math.abs

internal class WallpaperDrawable(
    private val frame: KeyboardWallpaper.Frame,
    baseColor: Int
) : Drawable() {
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val basePaint = Paint().apply { color = baseColor }
    private val veil = Paint().apply {
        color = ColorUtils.setAlphaComponent(
            if (frame.brightness < 0) Color.BLACK else Color.WHITE,
            abs(frame.brightness) * 255 / KeyboardWallpaper.MAX_BRIGHTNESS
        )
    }
    private val destination = RectF()
    private val viewport = RectF()
    private var layerAlpha = 255
    private var drawingTop = 0

    fun setDrawingTop(top: Int) {
        if (drawingTop == top) return
        drawingTop = top
        onBoundsChange(bounds)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        viewport.set(bounds)
        viewport.top = maxOf(viewport.top, drawingTop.toFloat())
        if (viewport.isEmpty) return
        val bitmap = frame.bitmap
        val scale = maxOf(viewport.width() / bitmap.width, viewport.height() / bitmap.height)
        val halfWidth = bitmap.width * scale / 2
        val halfHeight = bitmap.height * scale / 2
        val centerX = viewport.centerX()
        val centerY = viewport.centerY()
        destination.set(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight)
    }

    override fun draw(canvas: Canvas) {
        if (viewport.isEmpty) return
        val save = if (layerAlpha == 255) canvas.save() else canvas.saveLayerAlpha(viewport, layerAlpha)
        canvas.clipRect(viewport)
        canvas.drawRect(viewport, basePaint)
        canvas.drawBitmap(frame.bitmap, null, destination, bitmapPaint)
        if (veil.alpha != 0) canvas.drawRect(viewport, veil)
        canvas.restoreToCount(save)
    }

    fun sampleRow(screenY: Float): Int {
        if (viewport.isEmpty) return basePaint.color
        val bitmap = frame.bitmap
        val y = ((screenY - destination.top) / destination.height() * bitmap.height)
            .toInt().coerceIn(0, bitmap.height - 1)
        var red = 0
        var green = 0
        var blue = 0
        repeat(16) { index ->
            val screenX = viewport.left + viewport.width() * (index + .5f) / 16
            val x = ((screenX - destination.left) / destination.width() * bitmap.width)
                .toInt().coerceIn(0, bitmap.width - 1)
            val pixel = ColorUtils.compositeColors(
                veil.color, ColorUtils.compositeColors(bitmap.getPixel(x, y), basePaint.color)
            )
            red += Color.red(pixel)
            green += Color.green(pixel)
            blue += Color.blue(pixel)
        }
        return Color.rgb(red / 16, green / 16, blue / 16)
    }

    override fun setAlpha(alpha: Int) {
        layerAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bitmapPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated by Android")
    // The window format is chosen before layout sets the transparent drawer inset.
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
