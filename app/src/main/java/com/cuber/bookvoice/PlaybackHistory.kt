package com.cuber.bookvoice

import java.text.BreakIterator

/** Таймлайн прозвучавших фрагментов. Очередь синтеза и промежутки тишины в него не входят. */
internal class PlaybackHistory {
    data class Fragment(val pos: Long, val part: Int, val text: String, val shortFirst: Boolean)

    data class Resume(
        val fragment: Fragment,
        val filePositionMs: Long?,
        val textOffset: Int = 0,
    )

    private class Heard(
        val fragment: Fragment,
        val id: Long,
        val startedAt: Long,
        val fileStartMs: Long? = null,
        val speed: Float = 1f,
        val textStart: Int = 0,
    ) {
        val ranges = ArrayList<Pair<Long, Int>>()
        var durationMs = 0L
        var fileEndMs = 0L
        var finished = false

        val availableMs: Long
            get() = if (fileStartMs == null) durationMs else Math.round(fileEndMs / speed.toDouble())
    }

    private val heard = ArrayDeque<Heard>()
    private var active: Heard? = null
    val completedCount: Int get() = heard.size

    fun fileStarted(fragment: Fragment, id: Long, now: Long, startMs: Long, speed: Float) {
        active = Heard(fragment, id, now, startMs, speed)
    }

    fun fileEnded(id: Long, durationMs: Long?, now: Long) {
        val item = active?.takeIf { it.id == id } ?: return
        val start = item.fileStartMs ?: return
        val end = durationMs ?: (start + ((now - item.startedAt) * item.speed).toLong())
        finishFile(item, end)
    }

    fun directStarted(fragment: Fragment, id: Long, now: Long, resume: Resume?) {
        val item = active
        if (item != null && item.fileStartMs == null) {
            if (item.id == id) return
            directEnded(item.id, now)
        }
        val point = resume?.takeIf { it.fragment.pos == fragment.pos && it.fragment.part == fragment.part }
        active = Heard(point?.fragment ?: fragment, id, now, textStart = point?.textOffset ?: 0)
    }

    fun directRange(id: Long, now: Long, start: Int) {
        val item = active?.takeIf { it.fileStartMs == null && it.id == id } ?: return
        item.ranges += (now - item.startedAt).coerceAtLeast(0L) to (item.textStart + start)
    }

    fun directEnded(id: Long, now: Long) {
        val item = active?.takeIf { it.fileStartMs == null && it.id == id } ?: return
        item.finished = true
        item.durationMs = (now - item.startedAt).coerceAtLeast(0L)
        store(item)
    }

    fun pause(now: Long, fileId: Long?, filePositionMs: Long): Resume? {
        val current = active
        if (current != null) {
            if (current.fileStartMs == null) {
                current.durationMs = (now - current.startedAt).coerceAtLeast(0L)
                store(current)
            } else if (current.id == fileId) {
                finishFile(current, filePositionMs)
            }
        }
        active = null

        var remaining = REPLAY_MS
        for (index in heard.lastIndex downTo 0) {
            val item = heard[index]
            if (remaining > item.availableMs && index > 0) {
                remaining -= item.availableMs
                continue
            }
            val resume = if (item.fileStartMs != null) {
                Resume(item.fragment, (item.fileEndMs - Math.round(remaining * item.speed.toDouble())).coerceAtLeast(0L))
            } else {
                Resume(item.fragment, null, wordOffset(item, item.durationMs - remaining))
            }
            // При следующей паузе можно перейти в более ранний фрагмент, даже если
            // после продолжения прозвучала только малая часть текущего.
            while (heard.size > index) heard.removeLast()
            return resume
        }
        return null
    }

    fun clear() {
        active = null
        heard.clear()
    }

    private fun finishFile(item: Heard, positionMs: Long) {
        val start = checkNotNull(item.fileStartMs)
        item.fileEndMs = positionMs.coerceAtLeast(start)
        item.durationMs = Math.round((item.fileEndMs - start) / item.speed.toDouble())
        store(item)
    }

    private fun store(item: Heard) {
        active = null
        if (item.durationMs <= 0) return
        heard.addLast(item)
        var total = 0L
        var keep = 0
        for (i in heard.lastIndex downTo 0) {
            if (total >= 2 * REPLAY_MS || keep == MAX_FRAGMENTS) break
            total += heard[i].availableMs
            keep++
        }
        while (heard.size > keep) heard.removeFirst()
    }

    private fun wordOffset(item: Heard, targetMs: Long): Int {
        if (targetMs <= 0) return 0
        val text = Roles.stripped(item.fragment.text)
        val offset = when {
            item.ranges.isNotEmpty() -> item.ranges.lastOrNull { it.first <= targetMs }?.second ?: item.textStart
            item.finished -> item.textStart + ((text.length - item.textStart) * targetMs / item.durationMs).toInt()
            else -> item.textStart
        }.coerceAtMost(text.lastIndex)
        if (offset <= 0) return 0
        val words = BreakIterator.getWordInstance().apply { setText(text) }
        return if (words.isBoundary(offset)) offset else words.preceding(offset).coerceAtLeast(0)
    }

    private companion object {
        const val REPLAY_MS = 5_000L
        const val MAX_FRAGMENTS = 64
    }
}
