package site.gwghome.aicontrol.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ControlCommandQueueTest {
    private val group = ControlMoveGroup("drag-a", 1, 100, 200, listOf(1))

    @Test
    fun ordinaryMovesKeepLatestTargetAndEveryReceipt() {
        val queue = ControlCommandQueue<String>()
        queue.offer("start", group)
        queue.offer("move-1", group, move = true)
        queue.offer("move-2", group, move = true)
        queue.offer("move-3", group, move = true)
        queue.offer("end")
        val entries = List(5) { requireNotNull(queue.take()) }
        assertEquals(listOf("start", "move-1", "move-2", "move-3", "end"), entries.map { it.value })
        assertEquals(listOf(false, true, true, false, false), entries.map { it.superseded })
    }

    @Test
    fun explicitFinalTargetCannotBeReplacedAcrossBoundary() {
        val queue = ControlCommandQueue<String>()
        queue.offer("start", group)
        queue.offer("move", group, move = true)
        queue.offer("final-before-lift", group, move = true, boundary = true)
        queue.offer("later", group, move = true)
        assertEquals(listOf(false, false, false, false), List(4) { requireNotNull(queue.take()).superseded })
    }

    @Test
    fun shortSecondPressAndReleaseRemainInOrder() {
        val queue = ControlCommandQueue<String>()
        val two = group.copy(pointerIds = listOf(1, 2))
        queue.offer("start", group)
        queue.offer("press-second", two, move = true)
        queue.offer("two-move-1", two, move = true)
        queue.offer("two-move-2", two, move = true)
        queue.offer("lift-second", group, move = true)
        queue.offer("one-move-1", group, move = true)
        queue.offer("one-move-2", group, move = true)
        val entries = List(7) { requireNotNull(queue.take()) }
        assertEquals(listOf(false, false, true, false, false, true, false), entries.map { it.superseded })
        assertEquals(listOf("start", "press-second", "two-move-1", "two-move-2", "lift-second",
            "one-move-1", "one-move-2"), entries.map { it.value })
    }

    @Test
    fun differentDragGeometryAndPointerOrderNeverMerge() {
        val groups = listOf(group, group.copy(dragId = "drag-b"), group.copy(screenEpoch = 2),
            group.copy(width = 200), group.copy(height = 300), group.copy(pointerIds = listOf(2, 1)),
            group.copy(pointerIds = listOf(1, 2)))
        val queue = ControlCommandQueue<Int>()
        groups.forEachIndexed { index, value -> queue.offer(index, value, move = true) }
        assertEquals(List(groups.size) { false }, List(groups.size) { requireNotNull(queue.take()).superseded })
    }

    @Test
    fun anotherActionBreaksMovementCoalescing() {
        val queue = ControlCommandQueue<String>()
        queue.offer("start", group)
        queue.offer("move-before", group, move = true)
        queue.offer("global")
        queue.offer("move-after", group, move = true)
        assertEquals(listOf(false, false, false, false), List(4) { requireNotNull(queue.take()).superseded })
    }

    @Test
    fun clockPreservesLatestDatagramButEndSupersedesIt() {
        val queue = ControlCommandQueue<String>()
        queue.offerLatestMove("old")
        queue.offerLatestMove("latest")
        queue.offer("clock", preserveLatestMove = true)
        assertEquals("clock", requireNotNull(queue.take()).value)
        assertEquals("latest", requireNotNull(queue.take()).value)

        queue.offerLatestMove("before-end")
        queue.offer("end")
        queue.offerLatestMove("after-end")
        assertEquals("end", requireNotNull(queue.take()).value)
        assertEquals("after-end", requireNotNull(queue.take()).value)
    }

    @Test
    fun executingMoveIsNotReplacedByNewTargets() {
        val queue = ControlCommandQueue<String>()
        queue.offer("start", group)
        queue.take()
        queue.offer("executing", group, move = true)
        val executing = requireNotNull(queue.take())
        queue.offer("pending-1", group, move = true)
        queue.offer("pending-2", group, move = true)
        assertFalse(executing.superseded)
        assertTrue(requireNotNull(queue.take()).superseded)
        assertFalse(requireNotNull(queue.take()).superseded)
    }

    @Test
    fun capacityIncludesSupersededReceiptsAndCloseReturnsAllIds() {
        val queue = ControlCommandQueue<String>(3)
        assertTrue(queue.offer("start", group))
        assertTrue(queue.offer("old", group, move = true))
        assertTrue(queue.offer("latest", group, move = true))
        assertFalse(queue.offer("overflow", group, move = true))
        assertEquals(listOf("start", "old", "latest"), queue.close())
        assertNull(queue.take())
        assertFalse(queue.offer("after-close"))
        assertEquals(emptyList<String>(), queue.close())
    }

    @Test
    fun closeWakesIdleWorkerAndIsolatedQueueRemainsUsable() {
        val queue = ControlCommandQueue<String>()
        val other = ControlCommandQueue<String>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val entered = CountDownLatch(1)
            val waiting = worker.submit<ControlCommandQueue.Entry<String>?> {
                entered.countDown()
                queue.take()
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            queue.close()
            assertNull(waiting.get(1, TimeUnit.SECONDS))
            assertTrue(other.offer("other-viewer"))
            assertEquals("other-viewer", requireNotNull(other.take()).value)
        } finally {
            queue.close()
            other.close()
            worker.shutdownNow()
        }
    }
}
