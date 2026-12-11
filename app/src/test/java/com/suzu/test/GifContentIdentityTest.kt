package com.suzu.test

import com.suzu.test.resource.GifContentIdentity
import org.junit.Assert.*
import org.junit.Test

class GifContentIdentityTest {
    private val frame = byteArrayOf(0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0)
    private val header = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0, 0, 0, 0, -1, -1, -1)
    private val gif = header + frame + frame + byteArrayOf(0x3b)
    private fun identity(bytes: ByteArray) = GifContentIdentity.read(bytes.inputStream())

    @Test fun ignoresOnlyOpaqueDataOutsideTheCompletedGif() {
        val key = identity(gif)!!
        assertEquals(gif.size.toLong(), key.length)
        assertEquals(key, identity(gif + byteArrayOf(8, 9, 0x3b, 0x21)))
    }

    @Test fun everyByteInsideTheGifRemainsSignificant() {
        val palette = gif.clone().also { it[14] = 42 }
        val timing = header + byteArrayOf(0x21, 0xf9.toByte(), 4, 0, 10, 0, 0, 0) + frame + frame + byteArrayOf(0x3b)
        assertNotEquals(identity(gif), identity(palette))
        assertNotEquals(identity(gif), identity(timing))
    }

    @Test fun rejectsTruncationConcatenationAndInvalidStructure() {
        for (size in gif.indices) assertNull("truncated at $size", identity(gif.copyOf(size)))
        assertNull(identity(gif + gif))
        assertNull(identity(gif + "GIF".toByteArray()))
        assertNull(identity(header + byteArrayOf(0x3b)))
        assertNull(identity(header + frame.copyOf(frame.size - 2) + byteArrayOf(0, 0x3b)))
    }

    @Test fun checksCancellationWhileTraversingBlocks() {
        var calls = 0
        assertNotNull(GifContentIdentity.read(gif.inputStream()) { calls++ })
        assertTrue(calls > 3)
    }
}
