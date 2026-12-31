package com.suzu.test.resource.sync

/** The proposed revision only becomes common when the library transaction commits. */
internal data class SyncPlan(
    val revision: String,
    val target: SyncLibrary,
    val bindings: Map<String, String>,
    val held: Set<String>,
    val receive: SyncAssets,
    val send: SyncAssets
) {
    /** A failed transfer is not a deletion. Keep the local copy in its previous slot. */
    fun afterValidation(rejected: Set<String>, localRejected: Set<String>): SyncPlan {
        require(rejected.all { it in receive.keys || it in send.keys } && rejected.containsAll(localRejected)) {
            "电脑的资源校验结果无效。"
        }
        if (rejected.isEmpty()) return this
        return copy(target = target.copy(resources = target.resources.filterNot { it.key in rejected }),
            held = held + rejected)
    }

    companion object {
        fun create(
            local: SyncLibrary, skipped: Set<String>, revision: String, target: SyncLibrary,
            bindings: Map<String, String>, held: Set<String>, send: SyncAssets
        ): SyncPlan {
            require(held.containsAll(skipped) && target.resources.none { it.key in held }) { "同步跳过清单无效。" }
            val categories = target.categories.map { it.id }.toSet()
            val localIds = local.categories.map { it.id }.toSet()
            require(bindings.keys.all { it in categories } && bindings.values.toSet().size == bindings.size &&
                bindings.values.all { it in localIds }) { "分组同步映射无效。" }
            require(send.within(local) && send.within(target)) { "电脑请求的同步资源不在清单中。" }
            return SyncPlan(revision, target, bindings, held, SyncAssets.needed(local, target), send)
        }
    }
}
