package com.suzu.test.resource.lansync

import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncKey
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.resource.sync.syncId
import com.suzu.test.resource.sync.SyncExchange
import com.suzu.test.resource.sync.SyncExecutor
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.IOException

internal class LanReconciliation(private val library: AndroidSyncLibrary, private val cacheDir: File) {
    suspend fun run(client: LanSyncClient, report: (String, Int?) -> Unit): String {
        report("正在读取两端图库…", null)
        val peer = client.readMessage().getString("id")
        val device = library.device()
        require(syncId.matches(peer) && peer != device) { "电脑同步设备标识无效或与手机重复。" }
        client.writeMessage(JSONObject().put("id", device))
        val before = library.capture(device, peer)
        val plan = negotiate(client, before)
        val exchange = LanExchange(client, before.skipped.size, report)
        try {
            SyncExecutor(library, cacheDir).execute(before, plan, exchange) { step ->
                report(when (step) {
                    SyncExecutor.Step.PACKING -> "正在打包要同步的资源…"
                    SyncExecutor.Step.VALIDATING -> "正在校验同步资源…"
                    SyncExecutor.Step.APPLYING -> "正在应用同步…"
                }, null)
            }
        } catch (e: SyncExecutor.CommitFailure) {
            if (e.applied) throw IOException("两端均已应用，未能向电脑回报。", e.cause)
            throw IOException("电脑已应用，手机未能应用；可重新同步。${e.cause?.message.orEmpty()}", e.cause)
        }
        val skippedCount = exchange.skippedCount
        return if (skippedCount == 0) "两端同步完成。" else "两端同步完成，跳过 $skippedCount 个无法校验的表情。"
    }

    private fun negotiate(client: LanSyncClient, before: AndroidSyncLibrary.Capture): SyncPlan {
        val streaming = client.streamingSync
        if (!streaming && before.skipped.isNotEmpty()) throw IOException("图库含无法校验的表情。请更新电脑后再同步，以便安全跳过。")
        client.writeMessage(JSONObject().put("revision", before.revision ?: JSONObject.NULL).put("library", before.library.json())
            .apply { if (streaming) put("skipped", JSONArray(before.skipped)) })
        val reply = client.readMessage()
        if (!reply.isNull("error")) throw IOException(reply.getString("error"))
        val revision = reply.getString("revision")
        require(syncId.matches(revision)) { "电脑同步记录无效。" }
        val target = SyncLibrary.read(reply.getJSONObject("library"))
        val hold = if (streaming) readKeys(reply.getJSONArray("hold")) else emptySet()
        val bindingsJson = reply.getJSONObject("bindings")
        require(bindingsJson.length() <= target.categories.size) { "分组同步映射无效。" }
        val bindings = bindingsJson.keys().asSequence().associateWith(bindingsJson::getString)
        val send = SyncAssets.read(reply.getJSONObject("send"))
        return SyncPlan.create(before.library, before.skipped, revision, target, bindings, hold, send)
    }

    private inner class LanExchange(
        private val client: LanSyncClient, private val skipped: Int, private val report: (String, Int?) -> Unit
    ) : SyncExchange {
        override val streaming = client.streamingSync
        var skippedCount = 0

        override suspend fun receive(destination: File) =
            client.receivePackage(destination, streaming) { pct -> report("正在接收：$pct%", pct) }

        override suspend fun send(source: File) =
            client.sendPackage(source, streaming) { pct -> report("正在发送：$pct%", pct) }

        override suspend fun validate(localRejected: Set<String>): Set<String> {
            if (!streaming) {
                client.writeStatus(1)
                return emptySet()
            }
            client.writeMessage(JSONObject().put("skipped", JSONArray(localRejected)))
            val validation = client.readMessage()
            val rejected = readKeys(validation.getJSONArray("skipped"))
            skippedCount = validation.getInt("count")
            require(skippedCount >= skipped + rejected.size) { "电脑的资源校验结果无效。" }
            return rejected
        }

        override suspend fun awaitCommit() {
            if (!client.readDecision()) throw IOException("电脑未能应用同步，手机图库未更改。")
        }

        override suspend fun acknowledge(applied: Boolean) = client.writeStatus(if (applied) 1 else 0)
    }

    private fun readKeys(array: JSONArray): Set<String> {
        require(array.length() <= 35_000) { "同步跳过清单无效。" }
        return (0 until array.length()).map { array.getString(it) }.toSet().also {
            require(it.size == array.length() && it.all(SyncKey::matches)) { "同步跳过清单无效。" }
        }
    }
}
