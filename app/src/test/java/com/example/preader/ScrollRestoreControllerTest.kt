package com.example.preader

import com.example.preader.ui.screens.reader.ScrollRestoreController
import com.example.preader.ui.screens.reader.ScrollRestoreController.RestoreStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollRestoreControllerTest {

    @Test
    fun ignoresInitialZeroScrollBeforeRestoreCompletes() {
        val controller = ScrollRestoreController(initialRatio = 0.33, initialProgress = 33)

        val changed = controller.onScrollChanged(scrollY = 0, maxScroll = 2000)

        assertFalse(changed)
        assertEquals(0.33, controller.currentRatio, 0.0001)
        assertEquals(33, controller.currentProgress)
        assertFalse(controller.hasDirtyProgress)
        assertNull(controller.consumePendingSave())
    }

    @Test
    fun retriesWhenMaxScrollZeroAndDoesNotOverwriteSavedProgress() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 3,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 0))
        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 0))
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 0))

        assertFalse(controller.isPositionRestored)
        assertFalse(controller.onScrollChanged(scrollY = 0, maxScroll = 1500))
        assertEquals(0.33, controller.currentRatio, 0.0001)
        assertEquals(33, controller.currentProgress)
    }

    @Test
    fun rescrollsWhenContentHeightGrowsAndCompletesAfterStabilizing() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 10,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 0))

        val firstScroll = controller.nextRestoreStep(currentScrollY = 0, maxScroll = 1000)
        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), firstScroll)

        // Images finished loading, document grew before stabilizing
        val secondScroll = controller.nextRestoreStep(currentScrollY = 330, maxScroll = 2000)
        assertEquals(RestoreStep.ScrollTo(targetY = 660, finish = false), secondScroll)

        // Stable check 1
        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(currentScrollY = 660, maxScroll = 2000))
        assertFalse(controller.isPositionRestored)

        // Stable check 2 -> complete
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(currentScrollY = 660, maxScroll = 2000))
        assertTrue(controller.isPositionRestored)
        assertFalse(controller.hasDirtyProgress)
    }

    @Test
    fun rescrollsWhenContentHeightShrinks() {
        val controller = ScrollRestoreController(
            initialRatio = 0.5,
            initialProgress = 50,
            maxRestoreAttempts = 10,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.ScrollTo(targetY = 1000, finish = false), controller.nextRestoreStep(0, 2000))
        assertEquals(RestoreStep.ScrollTo(targetY = 500, finish = false), controller.nextRestoreStep(1000, 1000))
        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(500, 1000))
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(500, 1000))
        assertTrue(controller.isPositionRestored)
    }

    @Test
    fun rescrollsWhenWebViewSnapsBackToZero() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 10,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(330, 1000))
        // WebView unexpectedly snapped back to 0
        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        assertFalse(controller.isPositionRestored)
        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(330, 1000))
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(330, 1000))
        assertTrue(controller.isPositionRestored)
    }

    @Test
    fun respectsScrollToleranceBoundary() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 10,
            requiredStableChecks = 1
        )

        // First call establishes lastMaxScroll and sees mismatch
        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        // diff == 3 (> tolerance 2) -> scroll again
        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(327, 1000))
        // diff == 2 (<= tolerance 2) -> accepted as stable
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(328, 1000))
        assertTrue(controller.isPositionRestored)
    }

    @Test
    fun finalAttemptWithPositionMismatchDoesNotMarkRestoredBeforeSettling() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 2,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = true), controller.nextRestoreStep(0, 1000))

        // Not confirmed settled, so a clamped/bogus scrollY = 0 must not overwrite 33%
        assertFalse(controller.isPositionRestored)
        assertFalse(controller.onScrollChanged(scrollY = 0, maxScroll = 1000))
        assertEquals(0.33, controller.currentRatio, 0.0001)
        assertEquals(33, controller.currentProgress)
    }

    @Test
    fun finalAttemptWithMaxScrollChangedDoesNotMarkRestored() {
        val controller = ScrollRestoreController(
            initialRatio = 0.33,
            initialProgress = 33,
            maxRestoreAttempts = 2,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        // targetY for maxScroll=1004 is 331, matches scrollY=330 within tolerance, but maxScroll changed by 4
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(330, 1004))
        assertFalse(controller.isPositionRestored)
    }

    @Test
    fun clampedFinalScrollDoesNotOverwriteSavedProgress() {
        val controller = ScrollRestoreController(
            initialRatio = 0.80,
            initialProgress = 80,
            maxRestoreAttempts = 2,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.ScrollTo(targetY = 800, finish = false), controller.nextRestoreStep(0, 1000))
        assertEquals(RestoreStep.ScrollTo(targetY = 800, finish = true), controller.nextRestoreStep(0, 1000))

        // Height shrank right after final scrollTo; WebView clamped scrollY to 500/500
        assertFalse(controller.isPositionRestored)
        assertFalse(controller.onScrollChanged(scrollY = 500, maxScroll = 500))
        assertEquals(0.80, controller.currentRatio, 0.0001)
        assertEquals(80, controller.currentProgress)
    }

    @Test
    fun timedOutZeroMaxScrollIgnoresLateLayoutJumpWithoutUserGesture() {
        val controller = ScrollRestoreController(
            initialRatio = 0.80,
            initialProgress = 80,
            maxRestoreAttempts = 2,
            requiredStableChecks = 2
        )

        assertEquals(RestoreStep.Retry, controller.nextRestoreStep(0, 0))
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(0, 0))

        assertFalse(controller.onScrollChanged(scrollY = 120, maxScroll = 1000))
        assertEquals(0.80, controller.currentRatio, 0.0001)
        assertEquals(80, controller.currentProgress)
    }

    @Test
    fun runProgrammaticScrollSuppressesScrollCallbacks() {
        val controller = ScrollRestoreController(initialRatio = 0.0, initialProgress = 0)
        assertTrue(controller.isPositionRestored)

        var changed = true
        controller.runProgrammaticScroll {
            changed = controller.onScrollChanged(scrollY = 500, maxScroll = 1000)
        }

        assertFalse(changed)
        assertEquals(0.0, controller.currentRatio, 0.0001)
        assertEquals(0, controller.currentProgress)
    }

    @Test
    fun userScrollGestureMidRestoreCancelsRestoreAndAllowsScrollingToZero() {
        val controller = ScrollRestoreController(initialRatio = 0.33, initialProgress = 33)

        assertEquals(RestoreStep.ScrollTo(targetY = 330, finish = false), controller.nextRestoreStep(0, 1000))
        controller.onUserScrollGesture()
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 1000))

        val changed = controller.onScrollChanged(scrollY = 0, maxScroll = 1000)
        assertTrue(changed)
        assertEquals(0.0, controller.currentRatio, 0.0001)
        assertEquals(0, controller.currentProgress)

        val snapshot = controller.consumePendingSave()
        assertNotNull(snapshot)
        assertEquals(0.0, snapshot!!.positionRatio, 0.0001)
        assertEquals(0, snapshot.progressPercent)
        assertNull(controller.consumePendingSave())
    }

    @Test
    fun subEpsilonCumulativeDriftReportsDirty() {
        val controller = ScrollRestoreController(initialRatio = 0.0, initialProgress = 0)

        assertFalse(controller.onScrollChanged(scrollY = 3, maxScroll = 10000)) // 0.0003
        assertTrue(controller.onScrollChanged(scrollY = 6, maxScroll = 10000))  // 0.0006 > 0.0005
        assertTrue(controller.hasDirtyProgress)
        // Subsequent small increment while still dirty continues to return true (resets debounce)
        assertTrue(controller.onScrollChanged(scrollY = 9, maxScroll = 10000))
        val snapshot = controller.consumePendingSave()
        assertNotNull(snapshot)
        assertEquals(0.0009, snapshot!!.positionRatio, 0.00001)
        assertFalse(controller.hasDirtyProgress)
    }

    @Test
    fun sanitizesInvalidAndOutOfBoundsValues() {
        val nanController = ScrollRestoreController(initialRatio = Double.NaN, initialProgress = 50)
        assertEquals(0.0, nanController.targetRatio, 0.0001)
        assertTrue(nanController.isPositionRestored)

        val negController = ScrollRestoreController(initialRatio = -0.5, initialProgress = -10)
        assertEquals(0.0, negController.targetRatio, 0.0001)
        assertEquals(0, negController.currentProgress)

        val overController = ScrollRestoreController(initialRatio = 1.5, initialProgress = 150)
        assertEquals(1.0, overController.targetRatio, 0.0001)
        assertEquals(100, overController.currentProgress)

        overController.onUserScrollGesture()
        assertFalse(overController.onScrollChanged(scrollY = -20, maxScroll = 0))
        assertTrue(overController.onScrollChanged(scrollY = -20, maxScroll = 1000))
        assertEquals(0.0, overController.currentRatio, 0.0001)
        assertNotNull(overController.consumePendingSave())
        assertTrue(overController.onScrollChanged(scrollY = 2000, maxScroll = 1000))
        assertEquals(1.0, overController.currentRatio, 0.0001)
    }

    @Test
    fun onResetClearsProgressAndCancelsPendingRestoreWithoutMarkingDirty() {
        val controller = ScrollRestoreController(initialRatio = 0.33, initialProgress = 33)

        controller.onReset()

        assertTrue(controller.isPositionRestored)
        assertEquals(0.0, controller.currentRatio, 0.0001)
        assertEquals(0, controller.currentProgress)
        assertFalse(controller.hasDirtyProgress)
        assertEquals(RestoreStep.Done, controller.nextRestoreStep(currentScrollY = 0, maxScroll = 1000))
        assertFalse(controller.onScrollChanged(scrollY = 0, maxScroll = 1000))
    }

    @Test
    fun freshPageTracksScrollImmediately() {
        val controller = ScrollRestoreController(initialRatio = 0.0, initialProgress = 0)
        assertTrue(controller.isPositionRestored)
        assertFalse(controller.shouldAttemptRestore())

        assertTrue(controller.onScrollChanged(scrollY = 450, maxScroll = 1000))
        assertEquals(0.45, controller.currentRatio, 0.0001)
        assertEquals(45, controller.currentProgress)
        assertTrue(controller.hasDirtyProgress)
    }
}
