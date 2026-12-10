package com.suzu.test.ime.sender

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** GetWxToken protobuf: request wt_uid=1, wx_uid=2; response token=1, ts=2, expire=3. */
internal object WeChatTokenProtocol {
    class Reply(val token: String, val expiresInSeconds: Long) {
        override fun toString() = "GetWxTokenReply(redacted)"
    }

    fun request(ownUin: String, wxIdentifier: String): ByteArray {
        require(ownUin.toLong() > 0 && wxIdentifier.isNotEmpty())
        val out = ByteArrayOutputStream()
        for ((field, value) in listOf(1 to ownUin, 2 to wxIdentifier)) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.write(field shl 3 or 2)
            var size = bytes.size
            while (size >= 128) {
                out.write(size and 127 or 128)
                size = size ushr 7
            }
            out.write(size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    fun reply(bytes: ByteArray): Reply {
        var position = 0
        fun varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                require(position < bytes.size) { "Truncated protobuf varint" }
                val byte = bytes[position++].toInt() and 255
                require(shift != 63 || byte <= 1) { "Overflowing protobuf varint" }
                value = value or ((byte and 127).toLong() shl shift)
                if (byte < 128) return value
            }
            error("Invalid protobuf varint")
        }
        fun skip(length: Long) {
            require(length >= 0 && length <= bytes.size - position) { "Truncated protobuf field" }
            position += length.toInt()
        }
        var token = ""
        var expiry = 0L
        while (position < bytes.size) {
            val tag = varint()
            require(tag > 0 && tag ushr 3 > 0) { "Invalid protobuf tag" }
            when {
                tag == 10L -> {
                    val length = varint()
                    require(length >= 0 && length <= bytes.size - position) { "Truncated token field" }
                    token = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, position, length.toInt())).toString()
                    skip(length)
                }
                tag == 24L -> expiry = varint()
                tag and 7L == 0L -> varint()
                tag and 7L == 1L -> skip(8)
                tag and 7L == 2L -> skip(varint())
                tag and 7L == 5L -> skip(4)
                else -> error("Unsupported protobuf wire type")
            }
        }
        require(token.isNotEmpty() && expiry > 0 && expiry <= Long.MAX_VALUE / 1000) { "Missing token or valid expiry" }
        return Reply(token, expiry)
    }
}

/** Persist only in the app-private Keystore-encrypted cache. Never log, copy, or render. */
internal class WeChatTokenCredential(val ownUin: String, val token: String, val expiresAt: Long) {
    fun validAt(now: Long) = ownUin.toLongOrNull()?.let { it > 0 } == true && token.isNotEmpty() && expiresAt > now
    override fun toString() = "WeChatTokenCredential(redacted)"
}
