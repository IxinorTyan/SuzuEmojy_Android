package com.suzu.test.ui.cloud

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.resource.sync.CloudAction
import com.suzu.test.resource.sync.CloudResetException
import com.suzu.test.resource.sync.CloudSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException

internal enum class CloudStep(val action: String?) {
    LOGIN("连接 GitHub"), CODE("重新复制并打开 GitHub"), ACCESS("前往 GitHub 授权"),
    CHECK("重新检查"), SYNC("立即同步"), RECONNECT(null), BUSY(null), LOCKED(null)
}

internal data class CloudState(
    val step: CloudStep, val message: String, val account: String = "", val code: String = "",
    val url: String = "", val canCreate: Boolean = false, val s3: Boolean = false, val percent: Int? = null,
    val generation: String? = null
)

class CloudSyncViewModel(private val app: Application) : AndroidViewModel(app) {
    private val vault = CloudCredentials(app)
    private val mutable = MutableStateFlow(CloudState(CloudStep.BUSY, "正在读取登录信息…"))
    internal val state = mutable.asStateFlow()
    private var operation: Job? = null
    private var saved: JSONObject? = null
    private var pending: JSONObject? = null
    internal var openedCode = ""
    internal var checkOnReturn = false

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                saved = vault.load()
                ready()
            } catch (_: Exception) {
                mutable.value = CloudState(CloudStep.LOCKED, "无法读取本机登录，请退出后重新连接。")
            }
        }
    }

    private fun ready() {
        mutable.value = saved?.let {
            CloudState(CloudStep.SYNC, "同步表情、分组和关键词，包括删除操作。", it.getString("name"),
                s3 = it.optString("provider") == "s3")
        } ?: CloudState(CloudStep.LOGIN, "连接或创建私有图库。手机和电脑请使用同一 GitHub 账号。")
    }

    private fun run(status: String, block: suspend () -> Unit) {
        if (operation?.isActive == true) return
        val account = mutable.value.account
        val s3 = mutable.value.s3
        mutable.value = CloudState(CloudStep.BUSY, status, account, s3 = s3)
        operation = viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GitHubLogin.Access) {
                mutable.value = CloudState(CloudStep.ACCESS, e.message.orEmpty(), account, url = e.url,
                    canCreate = e.install && saved == null)
            } catch (e: GitHubLogin.Expired) {
                pending = null
                mutable.value = CloudState(CloudStep.LOGIN, e.message.orEmpty(), account)
            } catch (e: CloudResetException) {
                mutable.value = CloudState(CloudStep.RECONNECT, "云端图库已清空，本机图片已保留。", account,
                    s3 = s3, generation = e.generation)
            } catch (e: Exception) {
                val step = when {
                    pending != null -> CloudStep.CHECK
                    saved != null -> CloudStep.SYNC
                    else -> CloudStep.LOGIN
                }
                val message = when (e) {
                    is java.net.SocketTimeoutException, is java.net.SocketException, is java.net.UnknownHostException ->
                        "无法连接云端，请检查网络后重试。"
                    is IOException, is IllegalArgumentException -> e.message
                    else -> null
                }
                mutable.value = CloudState(step, message ?: "连接失败，请重试。", account, s3 = s3)
            }
        }
    }

    internal fun login() = run("正在获取登录码…") {
        val session = GitHubLogin.login { code ->
            mutable.value = CloudState(CloudStep.CODE, "在 GitHub 粘贴登录码并确认。", code = code, url = GitHubLogin.LOGIN)
        }
        saved?.let { session.put("user", it.getLong("user")).put("repo", it.getLong("repo")) }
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

    internal fun cancelReconnect() = ready()

    internal fun sync(action: CloudAction = CloudAction.SYNC, generation: String? = null) = run("正在连接云端…") {
        val session = checkNotNull(saved)
        val s3 = session.optString("provider") == "s3"
        val name = session.getString("name")
        val gallery = CloudSync(app, DatabaseProvider.getDatabase(app), action, generation) { message, done, total ->
            val percent = if (total > 0) (done.coerceIn(0, total) * 100L / total).toInt() else null
            val status = if (percent != null) "$message $done / $total（$percent%）" else message
            mutable.value = CloudState(CloudStep.BUSY, status, name, s3 = s3, percent = percent)
        }
        val count = if (s3) {
            gallery.syncS3(session.getString("endpoint"), session.getString("region"), session.getString("bucket"),
                session.getString("accessKey"), session.getString("secretKey"))
        } else {
            GitHubLogin.resume(session, vault)
            gallery.sync(session.getString("owner"), session.getLong("repo"), session.getString("access"))
        }
        val result = when {
            action == CloudAction.CLEAR -> "云端图库已清空，本机图片已保留。"
            gallery.skipped > 0 -> "已同步 $count 张表情，跳过 ${gallery.skipped} 张无法校验的图片。"
            else -> "同步完成，共 $count 张表情。"
        }
        mutable.value = CloudState(CloudStep.SYNC, result, name, s3 = s3)
    }

    internal fun disconnect() = run("正在退出…") {
        vault.clear()
        saved = null
        pending = null
        ready()
    }
}
