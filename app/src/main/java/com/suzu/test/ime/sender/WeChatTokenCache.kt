package com.suzu.test.ime.sender

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.suzu.test.log.TestLog
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Bounded candidate cache, not an account database. Every new input session must ask WeChat to check it. */
internal class WeChatTokenCache(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "wechat-token-cache-v1.enc"))
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var entries = emptyList<WeChatTokenCredential>()
    private var revision = 0

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "suzu-wechat-token-cache-v1"
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun load(done: () -> Unit) {
        val initialRevision = revision
        worker.execute {
            val loaded = try {
                if (!file.baseFile.exists()) emptyList() else {
                    val bytes = file.readFully()
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                    WeChatTokenCacheSnapshot.decode(cipher.doFinal(bytes, 12, bytes.size - 12),
                        SystemClock.elapsedRealtime(), System.currentTimeMillis())
                }
            } catch (error: Exception) {
                TestLog.i("WeChatProbe", "本地认证缓存不可用：${error.javaClass.simpleName}；改走动态认证（无图片提交）")
                emptyList()
            }
            main.post { if (revision == initialRevision) entries = loaded; done() }
        }
    }

    fun candidates(): List<WeChatTokenCredential> = entries.filter { it.validAt(SystemClock.elapsedRealtime()) }

    fun remember(credential: WeChatTokenCredential) {
        revision++
        entries = (listOf(credential) + candidates().filter { it.token != credential.token })
            .take(WeChatTokenCacheSnapshot.MAX_ENTRIES)
        persist()
    }

    fun clear() {
        revision++
        entries = emptyList()
        persist()
    }

    private fun persist() {
        val snapshot = entries.toList()
        worker.execute {
            try {
                val plain = WeChatTokenCacheSnapshot.encode(snapshot, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                val encrypted = cipher.iv + cipher.doFinal(plain)
                val stream = file.startWrite()
                try {
                    stream.write(encrypted)
                    file.finishWrite(stream)
                } catch (error: Exception) {
                    file.failWrite(stream)
                    throw error
                }
            } catch (error: Exception) {
                TestLog.i("WeChatProbe", "本地认证缓存未保存：${error.javaClass.simpleName}；当前认证仍可使用")
            }
        }
    }

    fun close() = worker.shutdown()
}
