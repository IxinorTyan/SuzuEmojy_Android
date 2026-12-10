package com.suzu.test.ime.sender

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Disk uses wall time; live credentials always use monotonic deadlines. A clock rollback drops the snapshot. */
internal object WeChatTokenCacheSnapshot {
    const val MAX_ENTRIES = 4

    fun encode(credentials: List<WeChatTokenCredential>, nowElapsed: Long, nowWall: Long): ByteArray {
        val current = credentials.filter { it.validAt(nowElapsed) }.distinctBy { it.token }.take(MAX_ENTRIES)
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(1)
                out.writeLong(nowWall)
                out.writeInt(current.size)
                for (credential in current) {
                    out.writeUTF(credential.ownUin)
                    out.writeUTF(credential.token)
                    out.writeLong(credential.expiresAt - nowElapsed)
                }
            }
        }.toByteArray()
    }

    fun decode(bytes: ByteArray, nowElapsed: Long, nowWall: Long): List<WeChatTokenCredential> =
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == 1)
            val writtenAt = input.readLong()
            val count = input.readInt()
            require(count in 0..MAX_ENTRIES)
            val elapsedWall = nowWall - writtenAt
            val result = mutableListOf<WeChatTokenCredential>()
            repeat(count) {
                val uin = input.readUTF()
                val token = input.readUTF()
                val lifetime = input.readLong()
                if (elapsedWall >= 0 && lifetime > elapsedWall && lifetime - elapsedWall <= Long.MAX_VALUE - nowElapsed) {
                    val credential = WeChatTokenCredential(uin, token, nowElapsed + lifetime - elapsedWall)
                    if (credential.validAt(nowElapsed)) result.add(credential)
                }
            }
            require(input.available() == 0)
            result.distinctBy { it.token }
        }
}
