package site.gwghome.aicontrol.server

import java.util.ArrayDeque

internal data class ControlMoveGroup(
    val dragId: String,
    val screenEpoch: Long,
    val width: Int,
    val height: Int,
    val pointerIds: List<Int>,
)

/** Bound all outstanding receipts as well as actions. A replaced move still gets one receipt. */
internal class ControlCommandQueue<T>(private val capacity: Int = 64) {
    class Entry<T>(val value: T, val mergeable: Boolean, val group: ControlMoveGroup?) {
        var superseded = false
            internal set
    }

    private val lock = Object()
    private val entries = ArrayDeque<Entry<T>>()
    private var previousGroup: ControlMoveGroup? = null
    private var closed = false

    fun offer(value: T, group: ControlMoveGroup? = null, move: Boolean = false, boundary: Boolean = false): Boolean =
        synchronized(lock) {
            if (closed || entries.size >= capacity) return false
            val mergeable = move && !boundary && group != null && group == previousGroup
            val last = entries.peekLast()
            if (mergeable && last?.mergeable == true && last.group == group) last.superseded = true
            entries.addLast(Entry(value, mergeable, group))
            previousGroup = group
            lock.notifyAll()
            true
        }

    fun take(): Entry<T>? = synchronized(lock) {
        while (entries.isEmpty() && !closed) lock.wait()
        if (closed) null else entries.removeFirst()
    }

    fun close(): List<T> = synchronized(lock) {
        closed = true
        entries.map { it.value }.also { entries.clear(); lock.notifyAll() }
    }
}
