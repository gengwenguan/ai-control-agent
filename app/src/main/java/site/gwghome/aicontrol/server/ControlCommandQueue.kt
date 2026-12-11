package site.gwghome.aicontrol.server

import java.util.ArrayDeque

internal data class ControlMoveGroup(
    val dragId: String,
    val screenEpoch: Long,
    val width: Int,
    val height: Int,
    val pointerIds: List<Int>,
)

/** Bound outstanding actions and any receipts still required after a move is replaced. */
internal class ControlCommandQueue<T>(
    private val capacity: Int = 64,
    private val discardSuperseded: (T) -> Boolean = { false },
) {
    class Entry<T>(val value: T, val mergeable: Boolean, val group: ControlMoveGroup?) {
        var superseded = false
            internal set
    }

    private val lock = Object()
    private val entries = ArrayDeque<Entry<T>>()
    private var latestMove: Entry<T>? = null
    private var previousGroup: ControlMoveGroup? = null
    private var closed = false

    fun offer(value: T, group: ControlMoveGroup? = null, move: Boolean = false, boundary: Boolean = false,
              preserveLatestMove: Boolean = false): Boolean =
        synchronized(lock) {
            if (closed) return false
            val mergeable = move && !boundary && group != null && group == previousGroup
            val last = entries.peekLast()
            val replaced = last?.takeIf { mergeable && it.mergeable && it.group == group }
            if (replaced != null && discardSuperseded(replaced.value)) {
                entries.removeLast()
            } else {
                if (entries.size >= capacity) return false
                replaced?.superseded = true
            }
            entries.addLast(Entry(value, mergeable, group))
            // The move arrived before this reliable command and can be superseded by it.
            if (!preserveLatestMove) latestMove = null
            previousGroup = group
            lock.notifyAll()
            true
        }

    fun offerLatestMove(value: T) = synchronized(lock) {
        if (!closed) {
            latestMove = Entry(value, false, null)
            lock.notifyAll()
        }
    }

    fun take(): Entry<T>? = synchronized(lock) {
        while (entries.isEmpty() && latestMove == null && !closed) lock.wait()
        if (closed) null else entries.pollFirst() ?: latestMove.also { latestMove = null }
    }

    fun close(): List<T> = synchronized(lock) {
        closed = true
        latestMove = null
        entries.map { it.value }.also { entries.clear(); lock.notifyAll() }
    }
}
