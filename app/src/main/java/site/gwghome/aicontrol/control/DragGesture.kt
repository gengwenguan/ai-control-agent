package site.gwghome.aicontrol.control

import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.graphics.Path
import android.os.Build

/** Android continuation and pointer-index rules, shared by dispatch and tests. */
@TargetApi(Build.VERSION_CODES.O)
internal object DragGesture {
    fun requiresReleaseBeforeAdd(previous: List<DragPointer>, target: List<DragPointer>): Boolean =
        previous.any { old -> target.none { it.id == old.id } } &&
            target.any { next -> previous.none { it.id == next.id } }

    fun touchStarts(previous: List<DragPointer>, target: List<DragPointer>, count: Int): Int =
        if (previous.none { old -> target.any { it.id == old.id } }) target.size
        else count + target.count { next -> previous.none { it.id == next.id } }

    data class Segment(
        val gesture: GestureDescription,
        val continuing: LinkedHashMap<Int, GestureDescription.StrokeDescription>,
    )

    fun segment(
        previous: List<DragPointer>,
        previousStrokes: Map<Int, GestureDescription.StrokeDescription>,
        target: List<DragPointer>,
        duration: Long,
    ): Segment {
        val strokes = linkedMapOf<Int, GestureDescription.StrokeDescription>()
        val builder = GestureDescription.Builder()
        for ((id, oldStroke) in previousStrokes) {
            val from = previous.first { it.id == id }.point
            val next = target.firstOrNull { it.id == id }
            val to = next?.point ?: from
            val stroke = oldStroke.continueStroke(path(from, to), 0, duration, next != null)
            builder.addStroke(stroke)
            if (next != null) strokes[id] = stroke
        }
        for (pointer in target) {
            if (pointer.id in previousStrokes) continue
            // Android 9's first sample must contain only old continuations.
            val delay = if (previousStrokes.isEmpty()) 0L else 1L
            val stroke = GestureDescription.StrokeDescription(
                path(pointer.point, pointer.point), delay, duration - delay, true,
            )
            builder.addStroke(stroke)
            strokes[pointer.id] = stroke
        }
        return Segment(builder.build(), strokes)
    }

    private fun path(from: PixelPoint, to: PixelPoint) = Path().apply {
        moveTo(from.x, from.y)
        if (to != from) lineTo(to.x, to.y)
    }
}
