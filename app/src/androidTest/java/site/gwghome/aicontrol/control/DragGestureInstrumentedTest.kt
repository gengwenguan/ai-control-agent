package site.gwghome.aicontrol.control

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Build
import android.test.AndroidTestCase

/** Requires API 26+. Uses real Android paths and stroke continuation contracts. */
@Suppress("DEPRECATION")
class DragGestureInstrumentedTest : AndroidTestCase() {
    private fun points(count: Int) = (1..count).map { DragPointer(it, PixelPoint(it * 10f, 20f)) }

    fun testAllTenPointersStartAndContinueTogether() {
        if (Build.VERSION.SDK_INT < 26) return
        val previous = points(GestureDescription.getMaxStrokeCount())
        val start = DragGesture.segment(emptyList(), emptyMap(), previous, 60)
        assertEquals(10, start.gesture.strokeCount)
        val target = previous.map { it.copy(point = PixelPoint(it.point.x + 30, 50f)) }
        val move = DragGesture.segment(previous, start.continuing, target, 200)
        assertEquals(10, move.gesture.strokeCount)
        assertEquals(previous.map { it.id }.toSet(), move.continuing.keys)
        for (i in target.indices) {
            val stroke = move.gesture.getStroke(i)
            assertEquals(0L, stroke.startTime)
            assertEquals(200L, stroke.duration)
            val measure = PathMeasure(stroke.path, false)
            val position = FloatArray(2)
            measure.getPosTan(0f, position, null)
            assertEquals(previous[i].point.x, position[0])
            assertEquals(previous[i].point.y, position[1])
            measure.getPosTan(measure.length, position, null)
            assertEquals(target[i].point.x, position[0])
            assertEquals(target[i].point.y, position[1])
        }
    }

    fun testNewPointersStartAfterExistingContinuationSample() {
        if (Build.VERSION.SDK_INT < 26) return
        val previous = points(1)
        val start = DragGesture.segment(emptyList(), emptyMap(), previous, 60)
        val add = DragGesture.segment(previous, start.continuing, points(5), 200)
        assertEquals(5, add.gesture.strokeCount)
        assertEquals(0L, add.gesture.getStroke(0).startTime)
        for (i in 1..4) {
            assertEquals(1L, add.gesture.getStroke(i).startTime)
            assertEquals(199L, add.gesture.getStroke(i).duration)
        }
    }

    fun testRemovingMiddlePointerOnlyEndsThatStroke() {
        if (Build.VERSION.SDK_INT < 26) return
        val previous = points(3)
        val start = DragGesture.segment(emptyList(), emptyMap(), previous, 60)
        val target = listOf(previous[0], previous[2])
        val remove = DragGesture.segment(previous, start.continuing, target, 60)
        assertEquals(setOf(1, 3), remove.continuing.keys)
        for (i in 0..2) {
            val path = Path().apply { moveTo(previous[i].point.x, previous[i].point.y) }
            if (i == 1) {
                try {
                    remove.gesture.getStroke(i).continueStroke(path, 0, 60, true)
                    fail("Released pointer must not be continuable")
                } catch (_: IllegalStateException) { }
            } else remove.gesture.getStroke(i).continueStroke(path, 0, 60, true)
        }
    }

    fun testEndReleasesEveryPointer() {
        if (Build.VERSION.SDK_INT < 26) return
        val previous = points(5)
        val start = DragGesture.segment(emptyList(), emptyMap(), previous, 60)
        val end = DragGesture.segment(previous, start.continuing, emptyList(), 20)
        assertEquals(5, end.gesture.strokeCount)
        assertTrue(end.continuing.isEmpty())
        for (i in previous.indices) {
            assertEquals(20L, end.gesture.getStroke(i).duration)
            val path = Path().apply { moveTo(previous[i].point.x, previous[i].point.y) }
            try {
                end.gesture.getStroke(i).continueStroke(path, 0, 60, true)
                fail("Ended stroke must not be continuable")
            } catch (_: IllegalStateException) { }
        }
    }
}
