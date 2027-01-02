package com.suzu.test.ui.cloud

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.resource.sync.CloudAction
import com.suzu.test.resource.sync.CloudDeleteException
import com.suzu.test.resource.sync.CloudGallery
import com.suzu.test.resource.sync.CloudPending
import com.suzu.test.resource.sync.CloudRecent
import com.suzu.test.resource.sync.CloudResetException
import com.suzu.test.resource.sync.CloudSelectionException
import com.suzu.test.resource.sync.CloudStaleException
import com.suzu.test.resource.sync.CloudSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal enum class CloudStep(val action: String?) {
    LOGIN("连接 GitHub"), CODE("重新复制并打开 GitHub"), ACCESS("前往 GitHub 授权"),
    CHECK("重新检查"), SYNC("立即同步"), RECONNECT(null), REVIEW(null), BUSY(null), LOCKED(null)
}

internal data class CloudRequest(
    val action: CloudAction = CloudAction.SYNC, val generation: String? = null,
    val resolve: CloudPending? = null, val keep: Boolean = false, val approval: String? = null
)

internal data class CloudState(
    val step: CloudStep, val message: String, val account: String = "", val code: String = "",
    val url: String = "", val canCreate: Boolean = false, val s3: Boolean = false, val percent: Int? = null,
    val generation: String? = null, val intervalMinutes: Int = 0, val lastSync: Long = 0, val recent: CloudRecent? = null,
    val conflicts: List<CloudPending> = emptyList(), val review: CloudRequest? = null, val reviewDeletes: Boolean = false
)

class CloudSyncViewModel(app: Application) : AndroidViewModel(app) {
    private val session = CloudSession.get(app)
    internal val state = session.state
    internal var openedCode = ""
    internal var checkOnReturn = false
    internal var conflictIndex = 0

    internal fun setInterval(intervalMinutes: Int) = session.setInterval(intervalMinutes)
    internal fun login() = session.login()
    internal fun checkAccess() = session.checkAccess()
    internal fun saveStorage(endpoint: String, region: String, bucket: String, accessKey: String, secretKey: String) =
        session.saveStorage(endpoint, region, bucket, accessKey, secretKey)
    internal fun cancelConfirmation() = session.cancelConfirmation()
    internal fun sync(action: CloudAction = CloudAction.SYNC, generation: String? = null) =
        session.sync(CloudRequest(action, generation))
    internal fun approve(request: CloudRequest) = session.sync(request)
    internal fun resolve(item: CloudPending, keep: Boolean) = session.sync(CloudRequest(resolve = item, keep = keep))
    internal suspend fun preview(item: CloudPending) = session.preview(item)
    internal fun disconnect() = session.disconnect()
}

/** One account, refresh token and transfer in the application process, independent of the screen. */
internal class CloudSession private constructor(private val app: Application) {
    companion object {
        private var instance: CloudSession? = null
        @Synchronized fun get(app: Application) = instance ?: CloudSession(app).also { instance = it }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val vault = CloudCredentials(app)
    private val mutable = MutableStateFlow(CloudState(CloudStep.BUSY, "正在读取登录信息…"))
    internal val state = mutable.asStateFlow()
    private val operation = Mutex()
    private var saved: JSONObject? = null
    private var pending: JSONObject? = null
    private var intervalMinutes = 0
    private val lastSync get() = saved?.optLong("lastSync") ?: 0L
    private val recent get() = saved?.optJSONObject("recent")?.let { CloudRecent.read(it) }
    private val conflicts get() = saved?.optJSONArray("conflicts")?.let { array ->
        List(array.length()) { CloudPending.read(array.getJSONObject(it)) }
    }.orEmpty()

    private val loaded = scope.launch(Dispatchers.IO) {
        try {
            saved = vault.load()
            intervalMinutes = CloudSyncJobService.intervalMinutes(app)
            if (lastSync == 0L) stopSchedule()
            ready()
        } catch (_: Exception) {
            CloudSyncJobService.schedule(app, 0)
            mutable.value = CloudState(CloudStep.LOCKED, "无法读取本机登录，请退出后重新连接。")
        }
    }

    private fun ready() {
        mutable.value = saved?.let {
            CloudState(CloudStep.SYNC, it.optString("status", "同步表情、分组和关键词，包括删除操作。"),
                it.getString("name"), s3 = it.optString("provider") == "s3", intervalMinutes = intervalMinutes, lastSync = lastSync,
                recent = recent, conflicts = conflicts, reviewDeletes = it.optBoolean("reviewDeletes"))
        } ?: CloudState(CloudStep.LOGIN, "连接或创建私有图库。手机和电脑请使用同一 GitHub 账号。")
    }

    private fun stopSchedule() {
        if (intervalMinutes != 0) CloudSyncJobService.schedule(app, 0)
        intervalMinutes = 0
    }

    internal fun setInterval(value: Int) {
        if (state.value.step != CloudStep.SYNC || value == intervalMinutes || lastSync == 0L) return
        run("正在设置定时同步…") {
            CloudSyncJobService.schedule(app, value)
            intervalMinutes = value
            ready()
        }
    }

    private fun run(status: String, block: suspend () -> Unit) {
        scope.launch { execute(status, block = block) }
    }

    private suspend fun execute(status: String, automatic: Boolean = false, block: suspend () -> Unit) {
        if (!operation.tryLock()) return
        val prior = mutable.value
        val account = prior.account
        val s3 = prior.s3
        mutable.value = CloudState(CloudStep.BUSY, status, account, s3 = s3, lastSync = lastSync, intervalMinutes = intervalMinutes)
        try {
            withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failure(e, account, s3, automatic)
                }
            }
        } catch (e: CancellationException) {
            if (mutable.value.step == CloudStep.BUSY) mutable.value = prior
            throw e
        } finally {
            operation.unlock()
        }
    }

    private fun failure(e: Exception, account: String, s3: Boolean, automatic: Boolean) {
        val offline = generateSequence<Throwable>(e) { it.cause }.any {
            it is java.net.SocketTimeoutException || it is java.net.SocketException || it is java.net.UnknownHostException
        }
        val transient = offline || e is CloudStaleException || e is CloudSelectionException ||
            generateSequence<Throwable>(e) { it.cause }.any {
            it is java.io.InterruptedIOException || it is javax.net.ssl.SSLException ||
                it.message?.contains(Regex("HTTP (429|5[0-9]{2})")) == true
        }
        val paused = intervalMinutes != 0 && !transient
        if (paused) stopSchedule()
        val result = when (e) {
            is GitHubLogin.Access -> CloudState(CloudStep.ACCESS, e.message.orEmpty(), account, url = e.url,
                canCreate = e.install && saved == null)
            is GitHubLogin.Expired -> {
                pending = null
                CloudState(CloudStep.LOGIN, e.message.orEmpty(), account)
            }
            is CloudResetException -> CloudState(if (automatic) CloudStep.SYNC else CloudStep.RECONNECT,
                "云端图库已清空，本机图片已保留。", account,
                s3 = s3, generation = e.generation)
            else -> {
                val step = when {
                    pending != null -> CloudStep.CHECK
                    saved != null -> CloudStep.SYNC
                    else -> CloudStep.LOGIN
                }
                val message = when {
                    offline -> "无法连接云端，请检查网络后重试。"
                    e is IOException || e is IllegalArgumentException -> e.message
                    else -> null
                }
                CloudState(step, message ?: "连接失败，请重试。", account, s3 = s3)
            }
        }
        val message = (if (paused) "定时同步已暂停。" else "") + result.message
        if (paused || e is CloudResetException) {
            saved?.let { session ->
                if (e is CloudResetException) clearHistory(session)
                session.put("lastSync", 0).put("status", message)
                try {
                    vault.save(session)
                } catch (_: Exception) {
                    mutable.value = CloudState(CloudStep.LOCKED, "无法保存本机登录，请退出后重新连接。")
                    return
                }
            }
        }
        mutable.value = result.copy(message = message, intervalMinutes = intervalMinutes, lastSync = lastSync, recent = recent, conflicts = conflicts)
    }

    internal fun login() = run("正在获取登录码…") {
        val session = GitHubLogin.login { code ->
            mutable.value = CloudState(CloudStep.CODE, "在 GitHub 粘贴登录码并确认。", code = code, url = GitHubLogin.LOGIN)
        }
        saved?.let {
            session.put("user", it.getLong("user")).put("repo", it.getLong("repo"))
                .put("conflicts", it.optJSONArray("conflicts")).put("reviewDeletes", it.optBoolean("reviewDeletes"))
        }
        pending = session
        mutable.value = CloudState(CloudStep.BUSY, "正在连接私有图库…")
        bind()
    }

    private fun bind() {
        val session = checkNotNull(pending)
        GitHubLogin.connect(session)
        vault.save(session)
        saved = session
        pending = null
        ready()
    }

    internal fun checkAccess() = run("正在检查授权…") {
        if (pending != null) bind()
        else {
            GitHubLogin.resume(checkNotNull(saved), vault)
            ready()
        }
    }

    internal fun saveStorage(endpoint: String, region: String, bucket: String, accessKey: String, secretKey: String) =
        run("正在保存连接…") {
            val session = JSONObject().put("provider", "s3").put("name", "S3 / $bucket")
                .put("endpoint", endpoint).put("region", region).put("bucket", bucket)
                .put("accessKey", accessKey).put("secretKey", secretKey)
            vault.save(session)
            saved = session
            ready()
        }

    internal fun cancelConfirmation() {
        if (state.value.step == CloudStep.RECONNECT || state.value.step == CloudStep.REVIEW) ready()
    }

    internal suspend fun scheduled() {
        loaded.join()
        if (intervalMinutes == 0 || lastSync == 0L || state.value.step != CloudStep.SYNC) return
        if (saved?.optBoolean("reviewDeletes") == true) return
        execute("正在连接云端…", automatic = true) { transfer(CloudRequest(CloudAction.AUTOMATIC)) }
    }

    internal fun sync(request: CloudRequest) {
        val required = when {
            request.approval != null -> CloudStep.REVIEW
            request.action == CloudAction.RECONNECT -> CloudStep.RECONNECT
            else -> CloudStep.SYNC
        }
        if (state.value.step != required) return
        if (request.approval != null && state.value.review != request) return
        run("正在连接云端…") { transfer(request) }
    }

    private fun clearHistory(session: JSONObject) {
        session.remove("recent")
        session.remove("conflicts")
        session.remove("reviewDeletes")
    }

    internal suspend fun browse(): CloudGallery {
        loaded.join()
        val copy = operation.withLock {
            withContext(Dispatchers.IO) {
                val session = saved ?: throw IOException("请先连接云端图库。")
                if (session.optString("provider") != "s3") {
                    if (session.optLong("repo") <= 0) throw IOException("请先连接私有图库。")
                    if (session.getLong("expires") <= System.currentTimeMillis() / 1000 + 60)
                        GitHubLogin.resume(session, vault)
                }
                readAccess(session)
            }
        }
        return CloudSync(app, DatabaseProvider.getDatabase(app)).browse(copy)
    }

    private fun readAccess(session: JSONObject) = JSONObject(session, arrayOf(
        "provider", "endpoint", "region", "bucket", "accessKey", "secretKey", "owner", "repo", "access"
    ))

    internal suspend fun preview(item: CloudPending): Bitmap? {
        val session = saved ?: return null
        return CloudSync(app, DatabaseProvider.getDatabase(app)).preview(readAccess(session), item)
    }

    private suspend fun transfer(request: CloudRequest) {
        val action = request.action
        val session = checkNotNull(saved)
        if (action == CloudAction.CLEAR) {
            stopSchedule()
            clearHistory(session)
            session.put("lastSync", 0).remove("status")
            vault.save(session)
        }
        val s3 = session.optString("provider") == "s3"
        val name = session.getString("name")
        val gallery = CloudSync(app, DatabaseProvider.getDatabase(app), action, request.generation,
            request.resolve, request.keep, request.approval) { message, done, total ->
            val percent = if (total > 0) (done.coerceIn(0, total) * 100L / total).toInt() else null
            val status = if (percent != null) "$message $done / $total（$percent%）" else message
            mutable.value = CloudState(CloudStep.BUSY, status, name, s3 = s3, percent = percent,
                intervalMinutes = intervalMinutes, lastSync = lastSync)
        }
        val count = try {
            if (s3) {
                gallery.syncS3(session.getString("endpoint"), session.getString("region"), session.getString("bucket"),
                    session.getString("accessKey"), session.getString("secretKey"))
            } else {
                GitHubLogin.resume(session, vault)
                gallery.sync(session.getString("owner"), session.getLong("repo"), session.getString("access"))
            }
        } catch (e: CloudDeleteException) {
            val files = if (e.localFiles > e.localCount) "（共 ${e.localFiles} 个文件）" else ""
            val message = "将从云端移除 ${e.cloudCount} 张，本机移除 ${e.localCount} 张$files。"
            vault.save(session.put("reviewDeletes", true).put("status", message + "请手动同步确认。"))
            if (action == CloudAction.AUTOMATIC) ready()
            else mutable.value = CloudState(CloudStep.REVIEW, message, name, s3 = s3, intervalMinutes = intervalMinutes,
                lastSync = lastSync, conflicts = conflicts, review = request.copy(approval = e.stamp))
            return
        }
        val result = when {
            action == CloudAction.CLEAR -> "云端图库已清空，本机图片已保留。"
            gallery.skipped > 0 -> "已同步 $count 张表情，跳过 ${gallery.skipped} 张无法校验的图片。"
            else -> "同步完成，共 $count 张表情。"
        }
        if (action != CloudAction.CLEAR) session.put("lastSync", System.currentTimeMillis())
        session.remove("reviewDeletes")
        session.put("conflicts", JSONArray(gallery.pending.map { it.json() }))
        gallery.recent?.let { session.put("recent", it.json()) }
        vault.save(session.put("status", result))
        ready()
    }

    internal fun disconnect() = run("正在退出…") {
        stopSchedule()
        vault.clear()
        saved = null
        pending = null
        ready()
    }
}
