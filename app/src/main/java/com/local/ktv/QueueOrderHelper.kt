package com.local.ktv

import java.util.Collections
import java.util.Random

/**
 * 已点歌单排序工具（支持上移、下移、置顶、随机打乱），
 * 始终保持正在播放的队首歌曲（若存在）位置不动。
 */
object QueueOrderHelper {

    /**
     * 计算第一个可调整顺序的待播歌曲下标：
     * 若当前正在播放的歌曲位于队首，则从下标 1 开始；否则从下标 0 开始。
     */
    @JvmStatic
    fun firstWaitingIndex(queue: List<Song>, currentSongId: String?): Int {
        if (queue.isEmpty() || currentSongId.isNullOrEmpty()) return 0
        return if (KtvStore.stableId(queue[0]) == currentSongId) 1 else 0
    }

    @JvmStatic
    fun moveToTop(queue: MutableList<Song>, songId: String, currentSongId: String?): Boolean {
        val start = firstWaitingIndex(queue, currentSongId)
        val idx = queue.indexOfFirst { KtvStore.stableId(it) == songId }
        if (idx < start || idx == start) return false
        val item = queue.removeAt(idx)
        queue.add(start, item)
        return true
    }

    @JvmStatic
    fun moveUp(queue: MutableList<Song>, songId: String, currentSongId: String?): Boolean {
        val start = firstWaitingIndex(queue, currentSongId)
        val idx = queue.indexOfFirst { KtvStore.stableId(it) == songId }
        if (idx <= start) return false
        Collections.swap(queue, idx, idx - 1)
        return true
    }

    @JvmStatic
    fun moveDown(queue: MutableList<Song>, songId: String, currentSongId: String?): Boolean {
        val start = firstWaitingIndex(queue, currentSongId)
        val idx = queue.indexOfFirst { KtvStore.stableId(it) == songId }
        if (idx < start || idx >= queue.size - 1) return false
        Collections.swap(queue, idx, idx + 1)
        return true
    }

    /**
     * 将待播歌曲随机打乱顺序（不动正在播放的队首歌曲）。
     * 待播 >= 2 首时尽量保证打乱后的顺序与打乱前不同，让用户能立即看到变化。
     */
    @JvmStatic
    fun shuffleWaiting(
        queue: MutableList<Song>,
        currentSongId: String?,
        random: Random = Random(),
    ): Boolean {
        val start = firstWaitingIndex(queue, currentSongId)
        val waitingCount = queue.size - start
        if (waitingCount < 2) return false
        val waiting = queue.subList(start, queue.size)
        val beforeIds = waiting.map { KtvStore.stableId(it) }
        repeat(6) {
            Collections.shuffle(waiting, random)
            if (waiting.map { KtvStore.stableId(it) } != beforeIds) return true
        }
        return true
    }
}
