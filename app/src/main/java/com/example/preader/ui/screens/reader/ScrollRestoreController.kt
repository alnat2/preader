package com.example.preader.ui.screens.reader

import com.example.preader.data.sanitizeRatio
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Guards WebView reading progress restoration and updates.
 *
 * Prevents initial/layout scroll callbacks (for example, scrollY = 0 before WebView finishes
 * laying out content) from overwriting a saved reading position before restoration completes
 * or the user actually scrolls.
 */
class ScrollRestoreController(
    initialRatio: Double,
    initialProgress: Int,
    private val maxRestoreAttempts: Int = DEFAULT_MAX_RESTORE_ATTEMPTS,
    private val requiredStableChecks: Int = DEFAULT_REQUIRED_STABLE_CHECKS
) {
    val targetRatio: Double = sanitizeRatio(initialRatio)

    var currentRatio: Double = targetRatio
        private set

    var currentProgress: Int = initialProgress.coerceIn(0, 100)
        private set

    var isPositionRestored: Boolean = targetRatio <= 0.0
        private set

    var userInteracted: Boolean = false
        private set

    var restoreAttempts: Int = 0
        private set

    private var stableChecks: Int = 0
    private var lastMaxScroll: Int = 0
    private var lastSavedRatio: Double = currentRatio
    private var lastSavedProgress: Int = currentProgress
    private var isProgrammaticScroll: Boolean = false

    val hasDirtyProgress: Boolean
        get() = abs(currentRatio - lastSavedRatio) > RATIO_EPSILON ||
            currentProgress != lastSavedProgress

    fun shouldAttemptRestore(): Boolean {
        return !isPositionRestored && !userInteracted && restoreAttempts < maxRestoreAttempts
    }

    /**
     * Evaluates the current WebView scroll metrics during restoration and returns the next action.
     */
    fun nextRestoreStep(currentScrollY: Int, maxScroll: Int): RestoreStep {
        if (!shouldAttemptRestore()) {
            return RestoreStep.Done
        }

        restoreAttempts++

        if (maxScroll <= 0) {
            return if (restoreAttempts >= maxRestoreAttempts) {
                RestoreStep.Done
            } else {
                RestoreStep.Retry
            }
        }

        val targetY = (targetRatio * maxScroll).roundToInt().coerceIn(0, maxScroll)
        val maxScrollChanged = lastMaxScroll > 0 && abs(maxScroll - lastMaxScroll) > SCROLL_TOLERANCE_PX
        val positionMismatch = abs(currentScrollY - targetY) > SCROLL_TOLERANCE_PX

        lastMaxScroll = maxScroll

        if (positionMismatch || maxScrollChanged) {
            stableChecks = 0
            return if (restoreAttempts >= maxRestoreAttempts) {
                // Do not mark isPositionRestored until targetY is actually confirmed settled;
                // otherwise a clamped/ignored final scrollTo could overwrite saved progress.
                if (positionMismatch) {
                    RestoreStep.ScrollTo(targetY, finish = true)
                } else {
                    RestoreStep.Done
                }
            } else {
                RestoreStep.ScrollTo(targetY, finish = false)
            }
        }

        stableChecks++
        if (stableChecks >= requiredStableChecks) {
            isPositionRestored = true
            return RestoreStep.Done
        }
        if (restoreAttempts >= maxRestoreAttempts) {
            return RestoreStep.Done
        }

        return RestoreStep.Retry
    }

    fun runProgrammaticScroll(block: () -> Unit) {
        isProgrammaticScroll = true
        try {
            block()
        } finally {
            isProgrammaticScroll = false
        }
    }

    fun onUserScrollGesture() {
        userInteracted = true
        isPositionRestored = true
    }

    /**
     * Processes a WebView scroll event.
     * Returns true when progress is dirty relative to the last saved snapshot.
     */
    fun onScrollChanged(scrollY: Int, maxScroll: Int): Boolean {
        if (isProgrammaticScroll || maxScroll <= 0) {
            return false
        }
        if (!isPositionRestored && !userInteracted) {
            return false
        }

        val ratio = sanitizeRatio(scrollY.toDouble() / maxScroll.toDouble())
        val progress = (ratio * 100.0).roundToInt().coerceIn(0, 100)

        currentRatio = ratio
        currentProgress = progress
        return hasDirtyProgress
    }

    fun onReset() {
        userInteracted = true
        isPositionRestored = true
        currentRatio = 0.0
        currentProgress = 0
        lastSavedRatio = 0.0
        lastSavedProgress = 0
        stableChecks = 0
        lastMaxScroll = 0
    }

    /**
     * Marks current progress as dispatched for persistence and returns the snapshot to write,
     * or null if nothing changed since the last save.
     */
    fun consumePendingSave(): ProgressSnapshot? {
        if (!hasDirtyProgress) {
            return null
        }
        val snapshot = ProgressSnapshot(currentRatio, currentProgress)
        lastSavedRatio = snapshot.positionRatio
        lastSavedProgress = snapshot.progressPercent
        return snapshot
    }

    data class ProgressSnapshot(
        val positionRatio: Double,
        val progressPercent: Int
    )

    sealed interface RestoreStep {
        data object Done : RestoreStep
        data object Retry : RestoreStep
        data class ScrollTo(val targetY: Int, val finish: Boolean) : RestoreStep
    }

    companion object {
        const val DEFAULT_MAX_RESTORE_ATTEMPTS = 25
        const val DEFAULT_REQUIRED_STABLE_CHECKS = 4
        const val SCROLL_TOLERANCE_PX = 2
        private const val RATIO_EPSILON = 0.0005
    }
}
