package com.suzu.test.ime

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImeHandoffCoordinatorTest {
    private val chat = ImeHost(7, "example.chat")
    private val textIme = "example.text/.Keyboard"
    private val appIme = "example.suzu/.Keyboard"
    private val savedEditor = ImeEditorRecovery.Identity("example.chat:id/editor", "EditText")

    @Test fun searchSurvivesOverlayFocusAndReleasesGuardAfterStableHostVisibility() = runTest {
        val platform = FakePlatform().apply { focused = ImeHost(8, ownPackage) }
        val handoff = coordinator(platform)

        assertTrue(handoff.openFromSearch(chat))
        advanceTimeBy(350)
        assertTrue(handoff.isPending())
        assertEquals(0, platform.clicks)
        platform.focused = chat
        platform.ownVisible = true
        advanceTimeBy(300)
        assertTrue(handoff.isPending())
        runCurrent()

        assertFalse(handoff.isPending())
        assertEquals(1, platform.guardsReleased)
        assertEquals(0, platform.searchClears)
        assertEquals(0, platform.selectionRestores)
    }

    @Test fun timeoutClearsSearchAndRestoresSelectionWithoutReopeningTextKeyboard() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        handoff.openFromSearch(chat)
        advanceUntilIdle()

        assertFalse(handoff.isPending())
        assertEquals(textIme, platform.selected)
        assertEquals(2, platform.clicks)
        assertEquals(1, platform.selectionRestores)
        assertEquals(0, platform.explicitTextSelections)
        assertEquals(1, platform.searchClears)
    }

    @Test fun explicitSwitchBackRequiresDestinationWindowAndUsesCapturedEditor() = runTest {
        val platform = FakePlatform().apply { selected = appIme; ownVisible = true }
        val handoff = coordinator(platform)
        handoff.restoreAndShow(textIme)
        advanceTimeBy(550)

        assertTrue(handoff.isPending())
        assertEquals(listOf(chat), platform.editorCaptures)
        assertEquals(listOf(savedEditor), platform.clickedEditors)
        assertEquals(setOf("example.text"), platform.observedImePackages)
        platform.textWindow = 99
        advanceUntilIdle()

        assertEquals(textIme, platform.selected)
        assertEquals(1, platform.explicitTextSelections)
        assertEquals(0, platform.selectionRestores)
        assertEquals(0, platform.searchClears)
    }

    @Test fun returningWaitsForContinuousVisibilityAcrossABriefHide() = runTest {
        val platform = FakePlatform().apply { selected = appIme; textWindow = 99 }
        val handoff = coordinator(platform)
        handoff.restoreAndShow(textIme)
        advanceTimeBy(75)
        assertTrue(platform.covered)
        platform.textWindow = null
        advanceTimeBy(50)
        platform.textWindow = 100
        advanceTimeBy(100)
        assertTrue(platform.covered)
        advanceTimeBy(50)
        assertFalse(platform.covered)
        assertTrue(handoff.isPending())
        advanceUntilIdle()
    }

    @Test fun directSwitchRecoversOriginalEditorAndRevealsBeforeStabilityCheck() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        handoff.openFromEditor()
        advanceTimeBy(550)
        assertEquals(listOf(savedEditor), platform.clickedEditors)
        platform.ownVisible = true
        runCurrent()
        assertTrue(platform.covered)
        advanceTimeBy(101)
        assertFalse(platform.covered)
        assertTrue(handoff.isPending())
        advanceUntilIdle()
        assertFalse(handoff.isPending())
    }

    @Test fun stableKeyboardWaitsForTheDraggedPageAndFirstFrame() = runTest {
        val platform = FakePlatform().apply { ownVisible = true; canReveal = false }
        val handoff = coordinator(platform)
        handoff.openFromEditor()
        advanceTimeBy(600)
        assertTrue(handoff.isPending())
        assertTrue(platform.covered)
        platform.canReveal = true
        advanceTimeBy(100)
        assertFalse(handoff.isPending())
        assertFalse(platform.covered)
    }

    @Test fun hostChangedWhilePreparingPanelDoesNotSwitchKeyboards() = runTest {
        val platform = FakePlatform()
        platform.onCover = { platform.focused = ImeHost(99, "other.app") }
        coordinator(platform).openFromEditor()
        advanceUntilIdle()
        assertEquals(textIme, platform.selected)
        assertFalse(platform.covered)
        assertEquals(0, platform.clicks)
    }

    @Test fun cancelledSwitchRemovesCoverWithoutClicking() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        handoff.openFromEditor()
        runCurrent()
        assertTrue(platform.covered)
        handoff.cancel()
        assertFalse(platform.covered)
        advanceUntilIdle()
        assertEquals(0, platform.clicks)
    }

    @Test fun boundImeGetsRecoveryRequestBeforeAnyEditorClick() = runTest {
        val platform = FakePlatform().apply { ownBound = true }
        val handoff = coordinator(platform)
        handoff.openFromEditor()
        advanceTimeBy(160)

        assertEquals(1, platform.showRequests)
        assertEquals(0, platform.clicks)
        platform.ownVisible = true
        advanceUntilIdle()
        assertEquals(0, platform.selectionRestores)
    }

    @Test fun lateNodeLookupCannotClickAfterRequestIsCancelled() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        platform.onEditorLookup = handoff::cancel
        handoff.openFromEditor()
        advanceUntilIdle()

        assertFalse(handoff.isPending())
        assertEquals(0, platform.clicks)
        assertEquals(0, platform.selectionRestores)
    }

    @Test fun replacementDoesNotRunOldSearchCleanupAgainstNewRequest() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        handoff.openFromSearch(chat)
        runCurrent()

        platform.ownVisible = true
        handoff.openFromEditor()
        advanceUntilIdle()

        assertFalse(handoff.isPending())
        assertEquals(0, platform.searchClears)
        assertEquals(0, platform.guardsReleased)
        assertEquals(0, platform.selectionRestores)
    }

    @Test fun userSelectionDuringHandoffIsPreserved() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        handoff.openFromSearch(chat)
        runCurrent()
        platform.selected = "example.other/.Keyboard"
        advanceUntilIdle()

        assertEquals("example.other/.Keyboard", platform.selected)
        assertEquals(1, platform.searchClears)
        assertEquals(0, platform.selectionRestores)
        assertEquals(0, platform.clicks)
    }

    @Test fun missingSavedSearchHostDoesNotStartAnUnrelatedHandoff() = runTest {
        val platform = FakePlatform()
        val handoff = coordinator(platform)
        assertFalse(handoff.openFromSearch(null))
        advanceUntilIdle()
        assertEquals(textIme, platform.selected)
        assertEquals(1, platform.searchClears)
    }

    private fun TestScope.coordinator(platform: FakePlatform) =
        ImeHandoffCoordinator(this, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, platform)

    private inner class FakePlatform : ImeHandoffCoordinator.Platform {
        var covered = false
        var onCover: () -> Unit = {}
        override suspend fun showCover(host: ImeHost, entering: Boolean) { covered = true; onCover() }
        var canReveal = true
        override fun tryRevealKeyboard(): Boolean {
            if (canReveal) covered = false
            return canReveal
        }
        override fun hideCover() { covered = false }
        override val ownPackage = "example.suzu"
        var selected: String? = textIme
        var focused: ImeHost? = chat
        var ownBound = false
        var ownVisible = false
        var textWindow: Int? = null
        var clicks = 0
        var showRequests = 0
        var explicitTextSelections = 0
        var selectionRestores = 0
        var searchClears = 0
        var guardsReleased = 0
        var onEditorLookup: () -> Unit = {}
        val observedImePackages = mutableSetOf<String>()
        val editorCaptures = mutableListOf<ImeHost>()
        val clickedEditors = mutableListOf<ImeEditorRecovery.Identity?>()

        override fun ownImeId() = appIme
        override fun selectedImeId() = selected
        override fun isOwnIme(id: String?) = id == appIme
        override fun selectOwnIme(): Boolean { selected = appIme; return true }
        override fun selectPreviousIme(id: String): Boolean { explicitTextSelections++; selected = id; return true }
        override fun restoreSelection() { selectionRestores++; selected = textIme }
        override fun focusedHost(known: ImeHost?) = focused
        override fun captureEditor(host: ImeHost): ImeEditorRecovery.Identity {
            editorCaptures += host
            return savedEditor
        }
        override fun visibleImeWindow(packageName: String, knownId: Int?): Int? {
            observedImePackages += packageName
            return textWindow
        }
        override fun ownImeShowing() = ownVisible
        override fun ownImeShowingFor(host: ImeHost) = ownVisible && focused == host
        override fun canShowOwnImeFor(host: ImeHost) = ownBound && focused == host
        override fun showOwnImeFor(host: ImeHost): Boolean { showRequests++; return true }
        override fun clickEditor(host: ImeHost, editor: ImeEditorRecovery.Identity?, lostFocusOnly: Boolean, stillAllowed: () -> Boolean): Boolean {
            onEditorLookup()
            if (!stillAllowed()) return false
            clicks++
            clickedEditors += editor
            return true
        }
        override fun clearSearch() { searchClears++ }
        override fun releaseSearchGuard() { guardsReleased++ }
        override fun log(message: String, failure: Throwable?) { if (failure != null) throw AssertionError(message, failure) }
    }
}
