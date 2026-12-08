package site.gwghome.aicontrol.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DragGestureTest {
    private fun pointers(vararg ids: Int) = ids.map { DragPointer(it, PixelPoint(10f, 20f)) }

    @Test fun addingOrRemovingAloneNeedsOneSegment() {
        assertFalse(DragGesture.requiresReleaseBeforeAdd(pointers(1), pointers(1, 2, 3)))
        assertFalse(DragGesture.requiresReleaseBeforeAdd(pointers(1, 2, 3), pointers(1, 3)))
        assertFalse(DragGesture.requiresReleaseBeforeAdd(pointers(1, 2, 3), emptyList()))
    }

    @Test fun reorderingRetainedPointersDoesNotReleaseThem() {
        assertFalse(DragGesture.requiresReleaseBeforeAdd(pointers(1, 2, 3), pointers(3, 1, 2)))
    }

    @Test fun replacingPointersNeedsReleaseBeforeAdd() {
        assertTrue(DragGesture.requiresReleaseBeforeAdd(pointers(1, 2, 3), pointers(1, 3, 4)))
        assertTrue(DragGesture.requiresReleaseBeforeAdd(pointers(1), pointers(2)))
    }

    @Test fun replacingAtCapacityAlsoNeedsTwoSegments() {
        val previous = (1..10).map { DragPointer(it, PixelPoint(10f, 20f)) }
        val target = previous.drop(1) + DragPointer(11, PixelPoint(10f, 20f))
        assertTrue(DragGesture.requiresReleaseBeforeAdd(previous, target))
    }

    @Test fun removalAndMovementDoNotReplenishPressAllowance() {
        assertEquals(10, DragGesture.touchStarts(pointers(1, 2, 3), pointers(1, 3), 10))
        val moved = pointers(3, 1).map { it.copy(point = PixelPoint(40f, 50f)) }
        assertEquals(10, DragGesture.touchStarts(pointers(1, 3), moved, 10))
    }

    @Test fun addingBeyondCumulativeLimitIsDetectedEvenWithFewActivePointers() {
        assertEquals(11, DragGesture.touchStarts(pointers(1), pointers(1, 2), 10))
        assertEquals(10, DragGesture.touchStarts(pointers(1), pointers(1, 2, 3), 8))
    }

    @Test fun reusedLiftedIdIsANewPress() {
        val afterRemoval = pointers(1, 3)
        assertEquals(4, DragGesture.touchStarts(afterRemoval, pointers(1, 2, 3), 3))
    }

    @Test fun liftingAllResetsAllowanceIncludingCompleteReplacement() {
        assertEquals(0, DragGesture.touchStarts(pointers(1, 2), emptyList(), 10))
        assertEquals(3, DragGesture.touchStarts(emptyList(), pointers(1, 2, 3), 0))
        assertEquals(2, DragGesture.touchStarts(pointers(1, 2), pointers(3, 4), 10))
        assertEquals(11, DragGesture.touchStarts(pointers(1, 2), pointers(2, 3), 10))
    }
}
