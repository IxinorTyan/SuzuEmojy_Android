package com.suzu.test.resource.sync

import com.suzu.test.resource.PackageIcons
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

/** Path-style S3. Only the manifest is mutable; all other library keys are content-addressed. */
internal class CloudS3(
    endpoint: String, private val region: String, bucket: String,
    private val accessKey: String, private val secretKey: String,
    private val progress: (String, Int, Int) -> Unit = { _, _, _ -> }
) : CloudStore {
    val identity: String
    private var etag: String? = null
    private var assets = ""

    init {
        val uri = URI(endpoint)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawPath in listOf("", "/") && uri.query == null && uri.fragment == null &&
            bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) &&
            region.matches(Regex("[a-zA-Z0-9-]+"))) { "请检查 HTTPS 端点、区域和桶名。" }
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        identity = "https://${uri.host.lowercase()}$port/$bucket/suzuemojy/v1/"
    }

    private fun mac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray())
    }

    private fun sign(connection: HttpsURLConnection, digest: String) {
        val time = timestamp.format(Instant.now())
        val day = time.take(8)
        val scope = "$day/$region/s3/aws4_request"
        val url = connection.url
        // Keys contain only validated bucket names, fixed ASCII paths and hex digests.
        val headers = "host:${url.authority}\nx-amz-content-sha256:$digest\nx-amz-date:$time\n"
        val names = "host;x-amz-content-sha256;x-amz-date"
        val request = "${connection.requestMethod}\n${url.path}\n${url.query.orEmpty()}\n$headers\n$names\n$digest"
        val key = mac(mac(mac(mac(("AWS4" + secretKey).toByteArray(), day), region), "s3"), "aws4_request")
        val stringToSign = "AWS4-HMAC-SHA256\n$time\n$scope\n${PackageIcons.sha256(request.toByteArray())}"
        val signature = mac(key, stringToSign).cloudHex()
        connection.setRequestProperty("x-amz-date", time)
        connection.setRequestProperty("x-amz-content-sha256", digest)
        connection.setRequestProperty("Authorization",
            "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$names, Signature=$signature")
    }

    private inline fun <T> request(
        method: String, path: String, condition: String? = null, bytes: ByteArray? = null, file: File? = null,
        response: (HttpsURLConnection) -> T
    ): T {
        val root = if (path.startsWith("?")) identity.removeSuffix("suzuemojy/v1/") else identity
        val connection = URL(root + path).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 150000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (condition != null) {
                connection.setRequestProperty(if (condition == "*") "If-None-Match" else "If-Match", condition)
            }
            val digest = if (file == null) PackageIcons.sha256(bytes ?: byteArrayOf())
                else path.substringAfterLast('/').substringBefore('.')
            sign(connection, digest)
            if (method == "PUT") {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(file?.length() ?: bytes!!.size.toLong())
                connection.outputStream.use { output ->
                    if (file != null) file.inputStream().use { it.copyTo(output, 65536) }
                    else output.write(bytes!!)
                }
            }
            return response(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun requireSuccess(status: Int) {
        if (status == 412 || status == 409) throw IOException("其他设备已更新云图库，请重新同步。")
        if (status !in 200..299) throw IOException("对象存储请求失败（HTTP $status）。")
    }

    private fun tag(value: String?): String =
        value?.takeIf { it.length > 2 && it.first() == '"' && it.last() == '"' }
            ?: throw IOException("对象存储未返回有效的版本标记。")

    private fun checkConditions() {
        val key = "check/" + UUID.randomUUID().toString().replace("-", "")
        val initial = request("PUT", key, "*", byteArrayOf(1)) {
            requireSuccess(it.responseCode)
            it.getHeaderField("ETag")
        }
        try {
            val first = tag(initial)
            val duplicate = request("PUT", key, "*", byteArrayOf(2)) { it.responseCode }
            if (duplicate != 412) throw IOException("此存储不支持防止重复创建。")
            request("PUT", key, first, byteArrayOf(3)) {
                requireSuccess(it.responseCode)
                if (tag(it.getHeaderField("ETag")) == first) throw IOException("此存储未更新版本标记。")
            }
            val stale = request("PUT", key, first, byteArrayOf(4)) { it.responseCode }
            if (stale != 412) throw IOException("此存储不支持版本保护。")
        } finally {
            request("DELETE", key) { requireSuccess(it.responseCode) }
        }
    }

    override fun read(): ByteArray? = request("GET", MANIFEST) { connection ->
        if (connection.responseCode == 404) return@request null
        requireSuccess(connection.responseCode)
        etag = tag(connection.getHeaderField("ETag"))
        connection.inputStream.use { input ->
            val body = ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (body.size() + count > CLOUD_MANIFEST_LIMIT) throw IOException("云图库清单过大。")
                body.write(buffer, 0, count)
            }
            body.toByteArray().also { bytes ->
                val doc = JSONObject(bytes.decodeToString())
                if (!doc.isNull("generation")) assets = doc.getString("generation") + "/"
            }
        }
    }

    private fun listImages(): List<String> {
        val keys = mutableListOf<String>()
        val owned = Regex("suzuemojy/v1/([a-f0-9]{32}/)?data/(images|category_icons)/[a-f0-9]{2}/[a-f0-9]{64}\\.(png|gif|jpg|jpeg|webp|bmp)")
        var cursor = ""
        do {
            var truncated = false
            var next = ""
            request("GET", "?${cursor}list-type=2&prefix=suzuemojy%2Fv1%2F") { connection ->
                requireSuccess(connection.responseCode)
                connection.inputStream.use { body ->
                    val xml = Xml.newPullParser()
                    xml.setInput(body, "UTF-8")
                    require(xml.nextTag() == XmlPullParser.START_TAG && xml.name == "ListBucketResult") { "无法列出云图库文件。" }
                    while (xml.next() != XmlPullParser.END_DOCUMENT) {
                        if (xml.eventType != XmlPullParser.START_TAG) continue
                        when (xml.name) {
                            "Key" -> xml.nextText().takeIf(owned::matches)?.let { keys.add(it.removePrefix("suzuemojy/v1/")) }
                            "IsTruncated" -> truncated = xml.nextText() == "true"
                            "NextContinuationToken" -> next = xml.nextText()
                        }
                    }
                }
            }
            if (!truncated) break
            require(next.isNotEmpty()) { "云图库文件列表不完整。" }
            val encoded = URLEncoder.encode(next, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
            cursor = "continuation-token=$encoded&"
        } while (true)
        return keys
    }

    override suspend fun clearCloud(marker: ByteArray, progress: (String, Int, Int) -> Unit) {
        val expected = request("HEAD", MANIFEST) {
            if (it.responseCode == 404) "*" else {
                requireSuccess(it.responseCode)
                tag(it.getHeaderField("ETag"))
            }
        }
        val keys = listImages()
        if (expected == "*") checkConditions()
        val locked = JSONObject(marker.decodeToString()).put("clearing", true).toString().toByteArray()
        val lease = request("PUT", MANIFEST, expected, locked) {
            requireSuccess(it.responseCode)
            tag(it.getHeaderField("ETag"))
        }
        for ((index, key) in keys.withIndex()) {
            currentCoroutineContext().ensureActive()
            request("DELETE", key) { requireSuccess(it.responseCode) }
            progress("正在清空云端图库", index + 1, keys.size)
        }
        request("PUT", MANIFEST, lease, marker) { requireSuccess(it.responseCode) }
    }

    override suspend fun download(paths: Collection<String>, write: suspend (String, InputStream) -> Unit) {
        for (path in paths) {
            currentCoroutineContext().ensureActive()
            request("GET", assets + path) { connection ->
                requireSuccess(connection.responseCode)
                connection.inputStream.use { write(path, it) }
            }
        }
    }

    override suspend fun publish(revision: String, manifest: ByteArray, paths: Set<String>, added: Map<String, File>) {
        if (etag == null) checkConditions()
        var done = 0
        for ((path, source) in added) {
            currentCoroutineContext().ensureActive()
            val status = request("PUT", assets + path, "*", file = source) { it.responseCode }
            if (status == 412) {
                // A previous upload may have succeeded even though the manifest was never published.
                download(listOf(path)) { _, input ->
                    val hash = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                    }
                    if (hash.digest().cloudHex() != path.substringAfterLast('/').substringBefore('.'))
                        throw IOException("云端已有图片校验失败。")
                }
            } else requireSuccess(status)
            progress("正在上传图片", ++done, added.size)
        }
        progress("正在更新云图库…", 0, 0)
        currentCoroutineContext().ensureActive()
        request("PUT", MANIFEST, etag ?: "*", manifest) {
            if (it.responseCode == 412) throw CloudStaleException()
            requireSuccess(it.responseCode)
        }
    }

    private companion object {
        const val MANIFEST = "data/manifest.json"
        val timestamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
    }
}
