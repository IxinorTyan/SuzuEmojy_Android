package com.suzu.test.ui.cloud

import android.os.SystemClock
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

/** The app is a public device client; the GitHub App's private key never belongs in the APK. */
internal object GitHubLogin {
    private const val CLIENT = "Iv23lit7FQN1OzetxHHW"
    private const val APP = 6496441L
    private const val NAME = "SuzuEmojy-Library"
    const val CREATE = "https://github.com/new?owner=@me&name=$NAME&visibility=private"
    const val LOGIN = "https://github.com/login/device"

    class Expired : IOException("GitHub 登录已过期，请重新登录。")
    class Access(val url: String, val install: Boolean) : IOException(
        if (install) "安装时选 Only select repositories，只勾选 $NAME。All repositories 会授权所有仓库。"
        else "请在 GitHub 允许 SuzuEmojy Sync 读写 $NAME。"
    )

    private fun request(url: String, token: String? = null, body: String? = null, missing: Int = 0): String? {
        val conn = URL(url).openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "SuzuEmojy-Android")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", if (token == null) "application/x-www-form-urlencoded" else "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            when (val status = conn.responseCode) {
                missing -> return null
                401 -> throw Expired()
                403 -> throw IOException("GitHub 拒绝了请求，请检查授权或稍后重试。")
                !in 200..299 -> throw IOException("GitHub 请求失败（$status）。")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun oauth(path: String, params: String = "") = JSONObject(
        request("https://github.com/login/$path", body = "client_id=$CLIENT$params")!!
    )

    private fun credentials(reply: JSONObject, session: JSONObject): JSONObject {
        val now = System.currentTimeMillis() / 1000
        return session.put("access", reply.getString("access_token"))
            .put("refresh", reply.getString("refresh_token"))
            .put("expires", now + reply.getLong("expires_in"))
            .put("refreshExpires", now + reply.getLong("refresh_token_expires_in"))
    }

    suspend fun login(prompt: (String) -> Unit): JSONObject {
        val code = oauth("device/code")
        val deadline = SystemClock.elapsedRealtime() + code.getLong("expires_in") * 1000
        val device = URLEncoder.encode(code.getString("device_code"), "UTF-8")
        var interval = code.getLong("interval") * 1000
        prompt(code.getString("user_code"))
        while (SystemClock.elapsedRealtime() + interval < deadline) {
            delay(interval)
            val reply = try {
                oauth("oauth/access_token", "&device_code=$device&grant_type=urn:ietf:params:oauth:grant-type:device_code")
            } catch (_: java.net.SocketException) { continue }
            catch (_: java.net.SocketTimeoutException) { continue }
            when (reply.optString("error")) {
                "authorization_pending" -> continue
                "slow_down" -> interval += 5000
                "" -> return credentials(reply, JSONObject())
                "access_denied" -> throw IOException("已取消 GitHub 登录。")
                else -> break
            }
        }
        throw IOException("登录码已失效，请重新登录。")
    }

    fun resume(session: JSONObject, vault: CloudCredentials) {
        val now = System.currentTimeMillis() / 1000
        if (now + 60 < session.getLong("expires")) {
            try { return connect(session) } catch (_: Expired) { /* try one rotation */ }
        }
        if (now >= session.getLong("refreshExpires")) throw Expired()
        val token = URLEncoder.encode(session.getString("refresh"), "UTF-8")
        val result = oauth("oauth/access_token", "&grant_type=refresh_token&refresh_token=$token")
        when (result.optString("error")) {
            "" -> vault.save(credentials(result, session)) // The previous refresh token is already invalid.
            "bad_refresh_token", "invalid_grant", "expired_token" -> throw Expired()
            else -> throw IOException("GitHub 暂时无法续期，请稍后重试。")
        }
        connect(session)
    }

    private fun installation(token: String, user: Long): JSONObject {
        var page = 1
        while (true) {
            val listing = JSONObject(request("https://api.github.com/user/installations?per_page=100&page=$page", token)!!)
            val installations = listing.getJSONArray("installations")
            for (i in 0 until installations.length()) {
                val item = installations.getJSONObject(i)
                if (item.getLong("app_id") == APP && item.getJSONObject("account").getLong("id") == user) return item
            }
            if (page * 100 >= listing.getInt("total_count")) break
            page++
        }
        throw Access("https://github.com/apps/suzuemojy-sync/installations/new/permissions?target_id=$user&target_type=User", true)
    }

    fun connect(session: JSONObject) {
        val token = session.getString("access")
        val api = "https://api.github.com"
        val user = JSONObject(request("$api/user", token)!!)
        val id = user.getLong("id")
        if (session.has("user") && session.getLong("user") != id) throw IOException("请使用原 GitHub 账号登录。")
        val installation = installation(token, id)
        val settings = "https://github.com/settings/installations/" + installation.getLong("id")
        val permissions = installation.getJSONObject("permissions")
        if (permissions.optString("contents") != "write") throw Access(settings, false)
        val owner = user.getString("login")
        val target = "$owner/$NAME"
        fun lookup() = request("$api/repos/$target", token, missing = 404)?.let { JSONObject(it) }
        var repo = lookup()
        if (session.has("repo") && repo?.getLong("id") != session.getLong("repo"))
            throw IOException("原图库不可用或已被替换，请检查 GitHub 授权。")
        if (repo == null) {
            if (permissions.optString("repository_creation") != "write") throw Access(settings, false)
            val body = JSONObject().put("name", NAME).put("private", true).put("auto_init", false)
            request("$api/user/repos", token, body.toString(), missing = 422)
            repo = lookup() ?: throw Access(settings, false)
        }
        if (repo.getString("full_name") != target || repo.getJSONObject("owner").getLong("id") != id ||
            !repo.getBoolean("private") || repo.getBoolean("archived") || !repo.getJSONObject("permissions").getBoolean("push"))
            throw IOException("$NAME 必须是当前账号可写的私有仓库。")
        session.put("user", id).put("repo", repo.getLong("id")).put("owner", owner).put("name", target)
    }
}
