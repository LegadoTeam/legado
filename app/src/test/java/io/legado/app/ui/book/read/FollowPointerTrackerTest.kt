package io.legado.app.ui.book.read

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowPointerTrackerTest {
    private val pointers = FollowPointerTracker()

    @Test fun newestFingerLeadsAndLiftingItReturnsToThePreviousFinger() {
        pointers.begin(19)
        pointers.pointerDown(4)
        pointers.pointerDown(11)
        assertEquals(11, pointers.activeId)
        assertTrue(pointers.pointerUp(11))
        assertEquals(4, pointers.activeId)
        assertTrue(pointers.pointerUp(4))
        assertEquals(19, pointers.activeId)
    }

    @Test fun liftingAnInactiveFingerDoesNotRebaseOrRestoreItLater() {
        pointers.begin(4)
        pointers.pointerDown(19)
        pointers.pointerDown(2)
        assertFalse(pointers.pointerUp(19))
        assertEquals(2, pointers.activeId)
        assertTrue(pointers.pointerUp(2))
        assertEquals(4, pointers.activeId)
    }

    @Test fun aFreshGestureOrRecoveryDiscardsOldIds() {
        pointers.begin(19)
        pointers.pointerDown(4)
        pointers.begin(8)
        assertTrue(pointers.pointerUp(8))
        assertEquals(-1, pointers.activeId)
        pointers.begin(4)
        pointers.clear()
        assertEquals(-1, pointers.activeId)
    }

    @Test fun reusedPointerIdIsNotResurrectedAfterAMissedRelease() {
        pointers.begin(4)
        pointers.pointerDown(19)
        pointers.pointerDown(4)
        assertTrue(pointers.pointerUp(4))
        assertEquals(19, pointers.activeId)
        assertTrue(pointers.pointerUp(19))
        assertEquals(-1, pointers.activeId)
    }
}
