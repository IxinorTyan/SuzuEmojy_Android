package com.suzu.test

import com.suzu.test.resource.sync.SyncCategory
import com.suzu.test.resource.sync.SyncIcon
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncMerge
import com.suzu.test.resource.sync.SyncMerge.Conflict
import com.suzu.test.resource.sync.SyncMerge.Kind
import com.suzu.test.resource.sync.SyncResource
import com.suzu.test.resource.sync.nextBaseline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergeTest {
    private val x = "1".repeat(32)
    private val y = "2".repeat(32)
    private val z = "3".repeat(32)
    private val rev = "4".repeat(32)
    private val a = SyncResource("p:" + "a".repeat(32), emptyList(), emptyList())
    private val b = a.copy(key = "f:" + "b".repeat(32))
    private val c = a.copy(key = "p:" + "c".repeat(32))
    private val d = a.copy(key = "p:" + "d".repeat(32))
    private val group = SyncCategory(x, "猫", SyncIcon("text", "😸"))
    private val tagged = a.copy(categories = listOf(x))
    private val base = SyncLibrary(listOf(group), listOf(tagged, b))
    private fun gallery(vararg items: SyncResource) = SyncLibrary(emptyList(), items.toList())

    @Test fun firstMergeJoinsNamesAndBindsEachLocalIdWithoutMovingTheSameImageTwice() {
        val icon = SyncIcon("image", "icons/" + "0".repeat(64) + ".png")
        val left = SyncLibrary(listOf(group.copy(icon = null)), listOf(tagged))
        val right = SyncLibrary(listOf(group.copy(id = y, icon = icon)),
            listOf(a, b.copy(categories = listOf(y))))
        val result = SyncMerge.reconcile(null, left, right, rev)
        val target = SyncLibrary(listOf(group.copy(icon = icon)), listOf(tagged, b.copy(categories = listOf(x))))
        assertEquals(target, result.other.target)
        assertEquals(target, result.preferred.target)
        assertEquals(mapOf(x to x), result.preferred.bindings)
        assertEquals(mapOf(x to y), result.other.bindings)
        assertEquals(setOf(b.key), result.other.send.keys)
        assertEquals(setOf(icon.value), result.other.send.icons)
        assertEquals(result.preferred.receive, result.other.send)
        assertEquals(false, result.preferred.send.any)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test fun deleteVersusEditIsReportedInEitherDirectionAndNeverSilentlyReversed() {
        val old = gallery(a, b)
        val edit = gallery(a.copy(keywords = listOf("新")), b)
        val delete = gallery(b)
        val removed = SyncMerge.reconcile(old, delete, edit, rev)
        val kept = SyncMerge.reconcile(old, edit, delete, rev)
        val expected = listOf(Conflict(Kind.RESOURCE_DELETE_EDIT, a.key))
        assertEquals(expected, removed.conflicts)
        assertEquals(expected, kept.conflicts)
        assertEquals(delete, removed.preferred.target)
        assertEquals(edit, kept.preferred.target)
        assertEquals(setOf(a.key), kept.other.receive.keys)
        assertEquals(listOf(a.key), removed.other.resourceChanges(listOf(a.key, b.key)).removed)
        val repeated = SyncMerge.reconcile(delete, delete, delete, rev)
        assertEquals(delete, repeated.other.target)
        assertTrue(repeated.conflicts.isEmpty())
    }

    @Test fun independentKeywordAndMembershipEditsDoNotTransferBytes() {
        val old = base.copy(resources = listOf(tagged.copy(keywords = listOf("a", "b"))))
        val left = old.copy(resources = listOf(a.copy(keywords = listOf("b", "猫"))))
        val right = old.copy(resources = listOf(tagged.copy(keywords = listOf("a", "😺"))))
        val result = SyncMerge.reconcile(old, left, right, rev)
        assertEquals(a.copy(keywords = listOf("猫", "😺")), result.other.target.resources.single())
        assertTrue(result.conflicts.isEmpty())
        assertEquals(false, result.other.receive.any || result.preferred.receive.any)
    }

    @Test fun folderDeletionConflictsWithMembershipChangesButNotWithLossOfAnImage() {
        val addMember = base.copy(resources = listOf(tagged, b.copy(categories = listOf(x))))
        val delete = gallery(a, b)
        val kept = SyncMerge.reconcile(base, addMember, delete, rev)
        assertEquals(listOf(Conflict(Kind.CATEGORY_DELETE_EDIT, x)), kept.conflicts)
        assertEquals(addMember, kept.preferred.target)
        val removed = SyncMerge.reconcile(base, delete, addMember, rev)
        assertEquals(kept.conflicts, removed.conflicts)
        assertEquals(delete, removed.other.target)
        val separateDeletes = SyncMerge.reconcile(base, base.copy(resources = listOf(b)), delete, rev)
        assertEquals(gallery(b), separateDeletes.preferred.target)
        assertTrue(separateDeletes.conflicts.isEmpty())
    }

    @Test fun conflictingFieldsIncludeClearedIconsAndNamesAreReservedBeforeSuffixing() {
        val name = "猫".repeat(251) + "😺"
        val left = base.copy(categories = listOf(group.copy(name = name, icon = null)))
        val right = base.copy(categories = listOf(group.copy(name = "改", icon = SyncIcon("text", "狗")),
            SyncCategory(y, name, null), SyncCategory(z, "猫".repeat(251) + " (2)", null)),
            resources = listOf(tagged, b.copy(categories = listOf(y))))
        val result = SyncMerge.reconcile(base, left, right, rev)
        assertEquals(setOf(Conflict(Kind.ICON, x), Conflict(Kind.NAME, x), Conflict(Kind.NAME_COLLISION, y)),
            result.conflicts.toSet())
        assertEquals(left.categories.single(), result.other.target.categories.first())
        assertEquals("猫".repeat(251) + " (3)", result.other.target.categories[1].name)
        assertEquals(listOf(y), result.other.target.resources.last().categories)
    }

    @Test fun ordersUseSurvivingAnchorsAndDoNotTreatNewImagesAsConflicts() {
        val old = gallery(a, b, c)
        val result = SyncMerge.reconcile(old, gallery(a, d, b, c), gallery(c, b, a), rev)
        assertEquals(gallery(c, d, b, a), result.preferred.target)
        assertTrue(result.conflicts.isEmpty())
        val both = SyncMerge.reconcile(old, gallery(b, c, a), gallery(c, b, a), rev)
        assertEquals(listOf(Conflict(Kind.RESOURCE_ORDER)), both.conflicts)
        assertEquals(gallery(b, c, a), both.other.target)
        val recovered = SyncMerge.reconcile(old, gallery(b, a, c), gallery(c, b, a), rev,
            previouslyHeld = setOf(b.key))
        assertTrue(recovered.conflicts.isEmpty())
        assertEquals(gallery(c, b, a), recovered.other.target)
    }

    @Test fun unreadableThenRecoveredImageDoesNotUndoTheOtherSidesDeletion() {
        val old = gallery(a, b, c)
        val held = setOf(b.key)
        val partial = SyncMerge.reconcile(old, gallery(a, c), gallery(a, c), rev, held = held)
        val history = partial.other.nextBaseline(old)
        assertEquals(old, history)
        val retry = SyncMerge.reconcile(history, gallery(a, c), old, rev, previouslyHeld = held)
        assertEquals(gallery(a, c), retry.other.target)
        assertTrue(retry.conflicts.isEmpty())
    }

    @Test fun repeatedPartialRoundAtTheLibraryLimitDoesNotPublishExtraRecoveryRows() {
        val old = SyncLibrary(emptyList(), (1..35_000).map { a.copy(key = "p:" + it.toString(16).padStart(32, '0')) })
        val held = setOf(old.resources.first().key)
        val current = old.copy(resources = old.resources.drop(1) + b)
        val first = SyncMerge.reconcile(old, current, old, rev, held = held)
        val history = first.other.nextBaseline(old)
        assertEquals(35_001, history.resources.size)
        val retry = SyncMerge.reconcile(history, current, current, rev, held = held, previouslyHeld = held)
        assertEquals(current, retry.other.target)
        assertTrue(!retry.other.send.any && !retry.other.receive.any)
        val recovered = SyncMerge.reconcile(history, current, current, rev, previouslyHeld = held)
        assertEquals(current, recovered.other.target)
        assertEquals(current, recovered.other.nextBaseline(history))
    }

    @Test fun deferringFolderDeletionDoesNotTurnAnUnchangedImageIntoAnEdit() {
        val partial = SyncMerge.reconcile(base, base, gallery(), rev, held = setOf(b.key))
        assertEquals(listOf(group), partial.other.target.categories)
        assertTrue(partial.other.target.resources.isEmpty())
        assertTrue(partial.conflicts.isEmpty())
        assertTrue(!partial.preferred.send.any)
        val edited = SyncMerge.reconcile(base, base.copy(resources = listOf(a, b)), gallery(), rev, held = setOf(b.key))
        assertEquals(listOf(Conflict(Kind.RESOURCE_DELETE_EDIT, a.key)), edited.conflicts)
        assertEquals(listOf(a), edited.preferred.target.resources)
        val recreated = SyncLibrary(listOf(group.copy(id = y)), emptyList())
        val reversed = SyncMerge.reconcile(base, recreated, base, rev, held = setOf(b.key))
        assertTrue(reversed.conflicts.isEmpty())
        assertTrue(reversed.preferred.target.resources.isEmpty())
    }

    @Test fun partialSyncDefersFolderDeletionAndKeepsOnlyLocalHeldSlots() {
        val result = SyncMerge.reconcile(base, gallery(b), base, rev, held = setOf(a.key))
        assertEquals(base.copy(resources = listOf(b)), result.preferred.target)
        assertEquals(base, result.preferred.nextBaseline(base))
        assertEquals(listOf(b.key), result.preferred.resourceChanges(listOf(b.key)).order)
        assertEquals(listOf(a.key, b.key), result.other.resourceChanges(listOf(a.key, b.key)).order)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(false, result.other.send.any)
        val unknown = SyncMerge.reconcile(base, gallery(a, b), base, rev, incomplete = true)
        assertEquals(base, unknown.preferred.target)
    }
}
