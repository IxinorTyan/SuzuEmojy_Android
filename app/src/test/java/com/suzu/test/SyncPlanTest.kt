package com.suzu.test

import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.resource.sync.SyncResource
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncPlanTest {
    private fun library(vararg keys: String) = SyncLibrary(emptyList(), keys.map {
        SyncResource(it, emptyList(), emptyList())
    })

    @Test fun skippedLocalAndRejectedUploadStayInPlaceButRejectedDownloadIsNotInserted() {
        val before = library("delete", "upload", "keep")
        val target = library("keep", "upload", "download", "bad")
        val plan = SyncPlan.create(before, setOf("unreadable"), "next", target, emptyMap(),
            setOf("unreadable"), SyncAssets(setOf("upload"), emptySet()))
        val approved = plan.afterValidation(setOf("bad", "upload"), setOf("bad"))
        val changes = approved.resourceChanges(listOf("delete", "unreadable", "upload", "keep"))
        assertEquals(listOf("delete"), changes.removed)
        assertEquals(listOf("keep", "unreadable", "upload", "download"), changes.order)
        assertEquals(setOf("keep", "download"), changes.updates.keys)
    }

    @Test fun keywordEditsNeedNoTransferAndReorderUsesTargetOrder() {
        val local = library("a", "b")
        val edited = local.resources.first().copy(keywords = listOf("猫", "😺"))
        val target = local.copy(resources = listOf(local.resources.last(), edited))
        val plan = SyncPlan.create(local, emptySet(), "next", target, emptyMap(), emptySet(),
            SyncAssets(emptySet(), emptySet()))
        assertEquals(false, plan.receive.any)
        val changes = plan.resourceChanges(listOf("a", "b"))
        assertEquals(listOf("b", "a"), changes.order)
        assertEquals(edited, changes.updates["a"])
    }
}
