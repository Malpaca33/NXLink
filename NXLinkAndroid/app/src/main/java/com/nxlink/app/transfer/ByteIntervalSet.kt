package com.nxlink.app.transfer

data class ByteInterval(val start: Long, val end: Long)

data class ByteIntervalResult(
    val addedBytes: Long,
    val uniqueBytes: Long,
    val contiguousOffset: Long
)

class ByteIntervalSet(val expectedSize: Long) {
    private val intervals = ArrayList<ByteInterval>()
    var uniqueBytes: Long = 0L
        private set

    val contiguousOffset: Long
        get() = if (intervals.isNotEmpty() && intervals[0].start == 0L) intervals[0].end else 0L

    val isComplete: Boolean
        get() = uniqueBytes >= expectedSize

    fun record(offset: Long, length: Long): ByteIntervalResult? {
        if (offset < 0L || length < 0L || offset > expectedSize || length > expectedSize - offset) {
            return null
        }
        if (length == 0L) {
            return ByteIntervalResult(0L, uniqueBytes, contiguousOffset)
        }
        val newStart = offset
        val newEnd = offset + length

        var low = 0
        var high = intervals.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (intervals[mid].end < newStart) low = mid + 1 else high = mid
        }

        var mergedStart = newStart
        var mergedEnd = newEnd
        var overlapBytes = 0L
        var idx = low
        while (idx < intervals.size && intervals[idx].start <= mergedEnd) {
            val cur = intervals[idx]
            val ovStart = maxOf(cur.start, newStart)
            val ovEnd = minOf(cur.end, newEnd)
            if (ovEnd > ovStart) overlapBytes += (ovEnd - ovStart)
            if (cur.start < mergedStart) mergedStart = cur.start
            if (cur.end > mergedEnd) mergedEnd = cur.end
            idx += 1
        }

        val added = length - overlapBytes
        val merged = ByteInterval(mergedStart, mergedEnd)
        if (idx > low) {
            intervals[low] = merged
            if (idx > low + 1) {
                intervals.subList(low + 1, idx).clear()
            }
        } else {
            intervals.add(low, merged)
        }
        uniqueBytes += added
        return ByteIntervalResult(added, uniqueBytes, contiguousOffset)
    }
}
