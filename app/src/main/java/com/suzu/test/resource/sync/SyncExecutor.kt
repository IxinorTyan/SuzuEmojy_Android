package com.suzu.test.resource.sync

import com.suzu.test.storage.CacheCleanManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** One exchange for an agreed plan. Files are borrowed only for the duration of each call. */
internal interface SyncExchange {
    val streaming: Boolean
    suspend fun receive(destination: File)
    suspend fun send(source: File)
    suspend fun validate(localRejected: Set<String>): Set<String>
    /** Return only after the other side commits. A refusal or lost decision must throw. */
    suspend fun awaitCommit()
    suspend fun acknowledge(applied: Boolean)
}

internal class SyncExecutor(private val library: AndroidSyncLibrary, private val cacheDir: File) {
    enum class Step { PACKING, VALIDATING, APPLYING }

    /** After a positive decision, a failed receipt is different from a failed local commit. */
    class CommitFailure(val applied: Boolean, cause: Exception) : IOException(cause)

    suspend fun execute(
        before: AndroidSyncLibrary.Capture, plan: SyncPlan, exchange: SyncExchange,
        common: SyncHistory.Checkpoint? = null, report: (Step) -> Unit = {}
    ) {
        val incoming = if (plan.receive.any) temporaryZip() else null
        try {
            transfer(before, plan, exchange, incoming, report)
            report(Step.VALIDATING)
            library.files.withPrepared(before.icons, plan, incoming, exchange.streaming) { prepared ->
                incoming?.delete()
                currentCoroutineContext().ensureActive()
                val rejected = exchange.validate(prepared.rejected)
                val approved = plan.afterValidation(rejected, prepared.rejected)
                currentCoroutineContext().ensureActive()
                exchange.awaitCommit()
                withContext(NonCancellable) {
                    try {
                        report(Step.APPLYING)
                        library.apply(before, approved, prepared, common)
                    } catch (e: Exception) {
                        runCatching { exchange.acknowledge(false) }
                        throw CommitFailure(false, e)
                    }
                    try { exchange.acknowledge(true) }
                    catch (e: Exception) { throw CommitFailure(true, e) }
                }
            }
        } finally {
            incoming?.delete()
        }
    }

    private suspend fun transfer(
        before: AndroidSyncLibrary.Capture, plan: SyncPlan, exchange: SyncExchange,
        incoming: File?, report: (Step) -> Unit
    ) {
        val outgoing = if (plan.send.any) temporaryZip() else null
        try {
            // Receive first on the wire. Wait for the export worker to exit before deleting its file.
            supervisorScope {
                val packing = outgoing?.let { file ->
                    if (incoming == null) report(Step.PACKING)
                    async(Dispatchers.IO) { library.files.export(before, file, plan.send, exchange.streaming) }
                }
                if (incoming != null) exchange.receive(incoming)
                if (packing != null) {
                    if (incoming != null && !packing.isCompleted) report(Step.PACKING)
                    packing.await()
                    exchange.send(outgoing)
                }
            }
        } finally {
            outgoing?.delete()
        }
    }

    private fun temporaryZip() = CacheCleanManager.temporaryTransfer(cacheDir)
}
