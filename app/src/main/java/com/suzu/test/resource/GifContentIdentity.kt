package com.suzu.test.resource

import java.io.BufferedInputStream
import java.io.InputStream
import java.security.MessageDigest

/** Encoded GIF identity through its structural trailer, never a decoded/fuzzy identity. */
internal data class GifContentIdentity(val md5: String, val length: Long) {
    companion object {
        fun read(input: InputStream, checkActive: () -> Unit = {}): GifContentIdentity? {
            val stream = BufferedInputStream(input, 64 * 1024)
            val digest = MessageDigest.getInstance("MD5")
            var position = 0L
            val buffer = ByteArray(64 * 1024)
            fun next(): Int {
                val value = stream.read()
                if (value >= 0) { digest.update(value.toByte()); position++ }
                return value
            }
            fun skip(count: Int): Boolean {
                var left = count
                while (left > 0) {
                    val read = stream.read(buffer, 0, minOf(left, buffer.size))
                    if (read < 0) return false
                    digest.update(buffer, 0, read)
                    position += read
                    left -= read
                }
                return true
            }
            fun table(flags: Int): Boolean = flags and 128 == 0 || skip(3 shl ((flags and 7) + 1))
            fun blocks(): Boolean {
                var data = false
                while (true) {
                    checkActive()
                    val count = next()
                    if (count == 0) return data
                    if (count < 0 || !skip(count)) return false
                    data = true
                }
            }
            val header = ByteArray(13)
            for (i in header.indices) {
                val value = next()
                if (value < 0) return null
                header[i] = value.toByte()
            }
            val signature = String(header, 0, 6, Charsets.US_ASCII)
            if (signature != "GIF87a" && signature != "GIF89a") return null
            if ((header[6].toInt() or header[7].toInt()) == 0 ||
                (header[8].toInt() or header[9].toInt()) == 0 || !table(header[10].toInt())) return null
            var frames = 0
            while (true) {
                checkActive()
                when (next()) {
                    0x3b -> {
                        if (frames == 0) return null
                        // A second complete or truncated GIF is not an opaque suffix.
                        if (stream.read() == 'G'.code && stream.read() == 'I'.code && stream.read() == 'F'.code) return null
                        return GifContentIdentity(digest.digest().joinToString("") { "%02x".format(it) }, position)
                    }
                    0x21 -> {
                        if (next() < 0) return null
                        // Extensions may have an empty data block.
                        while (true) {
                            checkActive()
                            val count = next()
                            if (count == 0) break
                            if (count < 0 || !skip(count)) return null
                        }
                    }
                    0x2c -> {
                        frames++
                        val image = IntArray(9) { next() }
                        if (image.any { it < 0 } || (image[4] or image[5]) == 0 || (image[6] or image[7]) == 0 ||
                            !table(image[8]) || next() !in 2..8 || !blocks()) return null
                    }
                    else -> return null
                }
            }
        }
    }
}
