package com.suzu.test.resource.clean

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.suzu.test.log.TestLog
import com.suzu.test.resource.hash.ResourceHasher
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer

sealed class CleanResult {
    data class StaticImage(
        val pngBytes: ByteArray,
        val width: Int,
        val height: Int,
        val md5: String
    ) : CleanResult()

    data class GifImage(
        val gifBytes: ByteArray,
        val width: Int,
        val height: Int,
        val md5: String
    ) : CleanResult()

    data class UnsupportedFormat(val reason: String) : CleanResult()
}

object ResourceCleaner {

    private const val MODULE = "ResourceCleaner"
    internal const val MAX_SIDE = 720

    /** Owns the decoded pixels until hashing and optional PNG encoding have finished. */
    class DecodedStaticImage internal constructor(
        private val bitmap: Bitmap, val md5: String, private val png: ByteArray? = null
    ) : AutoCloseable {
        val width: Int = bitmap.width
        val height: Int = bitmap.height

        fun encode(): CleanResult.StaticImage {
            return CleanResult.StaticImage(png ?: encodePng(bitmap), width, height, md5)
        }

        internal fun matches(file: File): Boolean {
            val other = ResourceHasher.decodeRgba(file) ?: return false
            try {
                return matches(other)
            } finally { other.recycle() }
        }

        internal fun matches(other: DecodedStaticImage): Boolean = matches(other.bitmap)

        private fun matches(other: Bitmap): Boolean {
            if (width != other.width || height != other.height) return false
            val left = ByteBuffer.allocate(width * height * 4)
            val right = ByteBuffer.allocate(left.capacity())
            bitmap.copyPixelsToBuffer(left)
            other.copyPixelsToBuffer(right)
            return left.array().contentEquals(right.array())
        }

        override fun close() = bitmap.recycle()
    }

    fun decodeStatic(bytes: ByteArray, normalize: Boolean = false): DecodedStaticImage? {
        val png = if (normalize) resizeIfNeeded(bytes, MAX_SIDE, animated = false) else null
        val bitmap = ResourceHasher.decodeRgba(png ?: bytes) ?: return null
        return try {
            DecodedStaticImage(bitmap, ResourceHasher.pixelMd5(bitmap), png)
        } catch (e: Throwable) {
            bitmap.recycle()
            throw e
        }
    }

    internal fun resizeIfNeeded(bytes: ByteArray, limit: Int, animated: Boolean): ByteArray? {
        require(limit in 1..MAX_SIDE)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (maxOf(bounds.outWidth, bounds.outHeight) <= limit) return null
        return requireNotNull(resize(bytes, null, bounds, limit, animated)) { "Unable to resize image" }
    }

    internal fun normalizeOversized(file: File, limit: Int = MAX_SIDE): ByteArray? {
        require(limit in 1..MAX_SIDE)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (maxOf(bounds.outWidth, bounds.outHeight) <= limit) return null
        val animated = file.inputStream().buffered().use { stream ->
            val input = DataInputStream(stream)
            try {
                when (bounds.outMimeType) {
                    "image/gif" -> !isSingleFrameGif(input)
                    "image/png" -> if (isAnimatedPng(input)) return null else false
                    "image/webp" -> if (isAnimatedWebP(input)) return null else false
                    else -> false
                }
            } catch (_: EOFException) { return null }
        }
        return resize(null, file.absolutePath, bounds, limit, animated)
    }

    private fun resize(bytes: ByteArray?, path: String?, bounds: BitmapFactory.Options, limit: Int, animated: Boolean): ByteArray? {
        val width = bounds.outWidth
        val height = bounds.outHeight
        // Keep sampled decoding for Android-only stills outside the desktop decoder's input range.
        if (animated || (width.toLong() * height <= 16_000_000L &&
                bounds.outMimeType !in setOf("image/heic", "image/heif", "image/avif"))) {
            return SharedResize.resize(bytes, path, limit, animated)
        }
        val side = maxOf(width, height)
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(side / (2 * limit)).coerceAtLeast(1)
        }
        val source = (if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            else BitmapFactory.decodeFile(path, options)) ?: return null
        fun fit(n: Int) = kotlin.math.round(n.toDouble() * limit / side).toInt().coerceAtLeast(1)
        try {
            val scaled = Bitmap.createScaledBitmap(source, fit(width), fit(height), true)
            return try { encodePng(scaled) } finally { if (scaled !== source) scaled.recycle() }
        } finally { source.recycle() }
    }

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG encoding failed" }
        return output.toByteArray()
    }

    internal fun isSingleFrameGif(bytes: ByteArray): Boolean {
        if (!ResourceHasher.isGif(bytes)) return false
        return try { isSingleFrameGif(DataInputStream(bytes.inputStream())) } catch (_: EOFException) { false }
    }

    private fun isSingleFrameGif(input: DataInputStream): Boolean {
        input.skipFully(10)
        val flags = input.readUnsignedByte()
        input.skipFully(2)
        var frames = 0
        fun table(packed: Int) {
            if (packed and 128 != 0) input.skipFully(3L * (2 shl (packed and 7)))
        }
        fun blocks() {
            while (true) {
                val size = input.readUnsignedByte()
                if (size == 0) return
                input.skipFully(size.toLong())
            }
        }
        table(flags)
        while (true) {
            when (input.readUnsignedByte()) {
                0x3b -> return frames == 1
                0x21 -> { input.skipFully(1); blocks() }
                0x2c -> {
                    if (++frames > 1) return false
                    input.skipFully(8)
                    table(input.readUnsignedByte())
                    input.skipFully(1)
                    blocks()
                }
                else -> return false
            }
        }
    }

    internal fun isAnimatedPng(bytes: ByteArray): Boolean {
        if (bytes.size < 8 || !bytes.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) return false
        return try { isAnimatedPng(DataInputStream(bytes.inputStream())) } catch (_: EOFException) { false }
    }

    private fun isAnimatedPng(input: DataInputStream): Boolean {
        input.skipFully(8)
        while (true) {
            val size = input.readInt()
            val type = input.readInt()
            if (size < 0 || type == 0x49444154 || type == 0x49454e44) return false // IDAT / IEND
            input.skipFully(size.toLong() + 4)
            if (type == 0x6163544c && size == 8) return true // acTL
        }
    }

    private fun isAnimatedWebP(input: DataInputStream): Boolean {
        input.skipFully(12)
        if (input.readInt() != 0x56503858) return false // VP8X
        input.skipFully(4)
        return input.readUnsignedByte() and 2 != 0 // Animation flag
    }

    private fun DataInputStream.skipFully(bytes: Long) {
        var left = bytes
        while (left > 0L) {
            val skipped = skip(left)
            if (skipped == 0L) {
                readUnsignedByte()
                left--
            } else left -= skipped
        }
    }

    fun sanitizeStatic(bytes: ByteArray): CleanResult {
        if (isAnimatedWebP(bytes)) {
            TestLog.w(MODULE, "sanitizeStatic: 拒绝处理动态 WebP (v1 不支持动态转码)")
            return CleanResult.UnsupportedFormat("Animated WebP is not supported in v1")
        }

        val decoded = decodeStatic(bytes)
            ?: return CleanResult.UnsupportedFormat("Failed to decode image bytes into RGBA Bitmap")
        return decoded.use { it.encode() }
    }

    fun passthroughGif(bytes: ByteArray): CleanResult {
        if (!ResourceHasher.isGif(bytes)) {
            TestLog.w(MODULE, "passthroughGif: 输入非合法 GIF 魔数")
            return CleanResult.UnsupportedFormat("Invalid GIF header")
        }
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            TestLog.w(MODULE, "passthroughGif: 无法读取 GIF 尺寸")
            return CleanResult.UnsupportedFormat("Failed to read GIF dimensions")
        }

        val fileMd5 = ResourceHasher.fileMd5(bytes)
        TestLog.i(
            MODULE,
            "passthroughGif: GIF 直通成功 (尺寸 ${bounds.outWidth}x${bounds.outHeight}, 大小=${bytes.size}, MD5=$fileMd5)"
        )
        return CleanResult.GifImage(
            gifBytes = bytes,
            width = bounds.outWidth,
            height = bounds.outHeight,
            md5 = fileMd5
        )
    }

    fun isAnimatedWebP(bytes: ByteArray): Boolean {
        if (bytes.size < 30) return false
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val webp = String(bytes, 8, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || webp != "WEBP") return false

        val searchLimit = minOf(bytes.size - 4, 1024)
        for (i in 12 until searchLimit) {
            if (bytes[i] == 'A'.code.toByte() &&
                bytes[i + 1] == 'N'.code.toByte() &&
                bytes[i + 2] == 'I'.code.toByte() &&
                bytes[i + 3] == 'M'.code.toByte()
            ) {
                return true
            }
        }
        return false
    }
}
