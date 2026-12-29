package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudFollowStateTest {

    @Test
    fun followPositionCanDetachAndRestore() {
        val state = SpeechFollowState()

        assertTrue(state.followReadAloudPosition)

        state.detachForManualNavigation()
        assertFalse(state.followReadAloudPosition)

        state.restoreForNewSpeechSession()
        assertTrue(state.followReadAloudPosition)
    }

    @Test
    fun manualNavigationKeepsSpeechNavigationDetachedUntilNewSession() {
        val state = SpeechFollowState()

        state.detachForManualNavigation()

        assertFalse(state.shouldSyncSpeechNavigation())
        assertFalse(state.followReadAloudPosition)

        state.restoreForNewSpeechSession()
        assertTrue(state.shouldSyncSpeechNavigation())
    }
    @Test
    fun pendingSeekRejectsOldFollowRestoration() {
        val state = SpeechFollowState()
        val token = state.beginPositionChange()
        state.restoreForNewSpeechSession()
        assertFalse(state.shouldApplySpeechProgressToVisibleReader(true))
        assertTrue(state.finishPositionChange(token))
        state.restoreForNewSpeechSession()
        assertTrue(state.shouldApplySpeechProgressToVisibleReader(true))
    }

    @Test
    fun stalePreparationCannotFinishNewSeek() {
        val state = SpeechFollowState()
        val old = state.beginPositionChange()
        val current = state.beginPositionChange()
        assertFalse(state.finishPositionChange(old))
        state.restoreForNewSpeechSession()
        assertFalse(state.followReadAloudPosition)
        assertTrue(state.finishPositionChange(current))
    }

    @Test
    fun failedSeekCanRemainDetachedAndStopClearsPending() {
        val state = SpeechFollowState()
        val token = state.beginPositionChange()
        assertTrue(state.finishPositionChange(token))
        assertFalse(state.followReadAloudPosition)
        val next = state.beginPositionChange()
        state.cancelPositionChanges()
        assertFalse(state.finishPositionChange(next))
        state.restoreForNewSpeechSession()
        assertTrue(state.followReadAloudPosition)
    }

    @Test
    fun manualDetachDuringPendingSeekBlocksAutoRestoreAndLateProgress() {
        val state = SpeechFollowState()
        val token = state.beginPositionChange()
        state.detachForManualNavigation()
        assertTrue(state.detachedDuringPending)
        assertFalse(state.shouldApplySpeechProgressToVisibleReader(true))
        assertFalse(state.shouldApplySpeechProgressToVisibleReader(false))
        assertTrue(state.finishPositionChange(token))
        assertFalse(state.followReadAloudPosition)
        assertFalse(state.shouldApplySpeechProgressToVisibleReader(true))
    }

    @Test
    fun cancelledSlowPreparationReleasesOwnTokenWithoutClearingNewerSeek() {
        val state = SpeechFollowState()
        // Slow preparation cancelled by a chapter switch releases its own token so new progress is not blocked.
        val slowToken = state.beginPositionChange()
        assertTrue(state.finishPositionChange(slowToken))
        assertEquals(null, state.pendingPosition)
        state.restoreForNewSpeechSession()
        assertTrue(state.shouldApplySpeechProgressToVisibleReader(true))

        // Slow preparation replaced by a newer seek must not clear the newer seek's token.
        val replaced = state.beginPositionChange()
        val newer = state.beginPositionChange()
        assertFalse(state.finishPositionChange(replaced))
        assertEquals(newer, state.pendingPosition)
        assertFalse(state.shouldApplySpeechProgressToVisibleReader(true))
        assertTrue(state.finishPositionChange(newer))
        assertEquals(null, state.pendingPosition)
    }

    @Test
    fun consecutiveFollowPageTurnsStayAttachedWhileManualDetachStillBreaksFollow() {
        val state = SpeechFollowState()
        val first = state.beginPositionChange(willFollow = true)
        assertTrue(state.isFollowingOrPendingFollow)
        // Second rapid page turn before first finishes sees pending follow and replaces the token.
        val second = state.beginPositionChange(willFollow = true)
        assertTrue(state.isFollowingOrPendingFollow)
        assertFalse(state.finishPositionChange(first))
        assertTrue(state.finishPositionChange(second))
        state.restoreForNewSpeechSession()
        assertTrue(state.followReadAloudPosition)

        // Manual scroll detach during pending follow breaks pending follow as well.
        val third = state.beginPositionChange(willFollow = true)
        state.detachForManualNavigation()
        assertFalse(state.isFollowingOrPendingFollow)
        assertTrue(state.detachedDuringPending)
        assertTrue(state.finishPositionChange(third))
        assertFalse(state.followReadAloudPosition)
    }
}
