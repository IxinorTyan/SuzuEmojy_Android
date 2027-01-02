package com.suzu.test.resource.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Browse the original repository by ID, without fetching commits or enumerating its files. */
internal class GitHubGallery(private val repo: Long, private val token: String) {
    private fun contents(path: String) = "repositories/$repo/contents/$path?ref=suzu-sync-v1"

    suspend fun manifest(): ByteArray? {
        require(repo > 0) { "请先连接私有图库。" }
        var bytes: ByteArray? = null
        request(contents("data/manifest.json"), allowMissing = true) { stream ->
            val buffer = ByteArray(65536)
            val out = ByteArrayOutputStream()
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(buffer)
                if (count < 0) break
                if (out.size() + count > CLOUD_MANIFEST_LIMIT) throw IOException("云图库清单过大。")
                out.write(buffer, 0, count)
            }
            bytes = out.toByteArray()
        }
        return bytes
    }

    suspend fun download(paths: Collection<String>, write: suspend (String, InputStream) -> Unit) {
        for (path in paths) request(contents(path)) { write(path, it) }
    }

    /** Contents returns 404 for an uninitialized library as well as denied access. */
    suspend fun verifiedRemote(owner: String): String {
        val target = "$owner/SuzuEmojy-Library"
        request("repos/$target", raw = false) {
            val info = JSONObject(it.bufferedReader().readText())
            if (info.getLong("id") != repo || info.getString("full_name") != target || !info.getBoolean("private"))
                throw IOException("原图库不可用或已被替换，请检查 GitHub 授权。")
        }
        return "https://github.com/$target.git"
    }

    private suspend fun request(path: String, raw: Boolean = true, allowMissing: Boolean = false,
                                consume: suspend (InputStream) -> Unit) {
        currentCoroutineContext().ensureActive()
        val connection = URL("https://api.github.com/$path").openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            connection.setRequestProperty("User-Agent", "SuzuEmojy-Android")
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json")
            val status = connection.responseCode
            if (status == 404 && allowMissing) return
            if (status != 200) throw IOException("GitHub 请求失败（HTTP $status）。")
            connection.inputStream.use { consume(it) }
        } finally {
            connection.disconnect()
        }
    }
}
