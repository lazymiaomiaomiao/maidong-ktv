package com.local.ktv

import java.io.File

/**
 * 本地歌曲缓存 LRU（最近最少使用）淘汰管理器。
 *
 * - 上限固定为 [MAX_CACHE_BYTES]（1 GB），仅管理已下载的歌曲视频缓存目录（不影响曲库 `muse.db`）；
 * - 使用单调递增时间戳 + 持久化索引文件（兼容文件系统粗粒度 mtime 限制），并同步更新文件 `lastModified`；
 * - 正在播放、已点队列中和正在下载的歌曲文件受到保护，不会被误删。
 */
class SongCacheLruManager(private val indexFile: File) {

    data class EvictionReport(
        val deletedFiles: List<File>,
        val freedBytes: Long,
        val remainingBytes: Long,
    )

    private val lock = Any()
    private val accessTimes = LinkedHashMap<String, Long>()
    private var loaded = false
    private var lastIssuedTimestamp = 0L

    /** 刷新文件最近使用时间（歌曲开始播放或下载完成/命中缓存时调用）。 */
    fun touch(file: File, nowMs: Long = System.currentTimeMillis()) {
        if (file.name.isBlank()) return
        val stamped: Long
        synchronized(lock) {
            ensureLoadedLocked()
            stamped = if (nowMs > lastIssuedTimestamp) nowMs else lastIssuedTimestamp + 1L
            lastIssuedTimestamp = stamped
            accessTimes[file.name] = stamped
            persistLocked()
        }
        runCatching { file.setLastModified(stamped) }
    }

    /** 返回当前缓存目录中已下载歌曲文件总字节数（不含 `.download`/`.tmp`/隐藏文件）。 */
    fun totalCachedBytes(cacheDir: File): Long =
        listCacheFiles(cacheDir).sumOf { it.length() }

    /**
     * 检查并按 LRU 顺序淘汰超出 [maxBytes] 的本地歌曲文件。
     *
     * @param cacheDir 歌曲缓存目录（如 `MaidongKTV/video/cloud-song`）
     * @param maxBytes 缓存上限字节数，默认 1 GB
     * @param protectedNames 受保护的文件名集合（当前正在唱、已点队列、下载中）
     */
    fun evictIfNeeded(
        cacheDir: File,
        maxBytes: Long = MAX_CACHE_BYTES,
        protectedNames: Set<String> = emptySet(),
        minFreeBytes: Long = 0L,
        onBeforeDelete: (File) -> Unit = {},
        onDeleted: (File) -> Unit = {},
    ): EvictionReport {
        val files = listCacheFiles(cacheDir)
        var remainingBytes = files.sumOf { it.length() }
        val startFreeBytes = runCatching { cacheDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val existingNames = files.mapTo(HashSet()) { it.name }

        val candidates: List<File>
        synchronized(lock) {
            ensureLoadedLocked()
            var indexChanged = false
            val staleKeys = accessTimes.keys.filter { it !in existingNames }
            if (staleKeys.isNotEmpty()) {
                staleKeys.forEach { accessTimes.remove(it) }
                indexChanged = true
            }
            if (remainingBytes <= maxBytes && startFreeBytes >= minFreeBytes) {
                if (indexChanged) persistLocked()
                return EvictionReport(emptyList(), 0L, remainingBytes)
            }
            candidates = files
                .filter { it.name !in protectedNames }
                .sortedWith(compareBy<File> { accessTimes[it.name] ?: it.lastModified() }.thenBy { it.name })
        }

        val deletedFiles = ArrayList<File>()
        var freedBytes = 0L
        for (file in candidates) {
            if (remainingBytes <= maxBytes && startFreeBytes + freedBytes >= minFreeBytes) break
            val size = file.length()
            runCatching { onBeforeDelete(file) }
            if (file.delete()) {
                remainingBytes = (remainingBytes - size).coerceAtLeast(0L)
                freedBytes += size
                deletedFiles.add(file)
                synchronized(lock) {
                    accessTimes.remove(file.name)
                }
                runCatching { onDeleted(file) }
            }
        }

        synchronized(lock) {
            persistLocked()
        }
        return EvictionReport(deletedFiles, freedBytes, remainingBytes)
    }

    private fun listCacheFiles(cacheDir: File): List<File> =
        cacheDir.listFiles().orEmpty().filter { file ->
            file.isFile &&
                !file.name.startsWith(".") &&
                !file.name.endsWith(".download") &&
                !file.name.endsWith(".tmp")
        }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!indexFile.isFile) return
        runCatching {
            indexFile.readLines(Charsets.UTF_8).forEach { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab >= line.length - 1) return@forEach
                val ts = line.substring(0, tab).toLongOrNull() ?: return@forEach
                val name = line.substring(tab + 1)
                if (name.isNotEmpty()) {
                    accessTimes[name] = ts
                    if (ts > lastIssuedTimestamp) lastIssuedTimestamp = ts
                }
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            indexFile.parentFile?.mkdirs()
            val content = buildString {
                accessTimes.forEach { (name, ts) ->
                    append(ts).append('\t').append(name).append('\n')
                }
            }
            val tmp = File(indexFile.parentFile, "${indexFile.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        /** 本地歌曲缓存上限：1 GB（1024 MB）。 */
        const val MAX_CACHE_BYTES: Long = 1L * 1024L * 1024L * 1024L

        @Volatile
        private var sharedInstance: SongCacheLruManager? = null

        @JvmStatic
        fun defaultInstance(): SongCacheLruManager {
            val current = sharedInstance
            if (current != null) return current
            return synchronized(this) {
                sharedInstance ?: SongCacheLruManager(File(AppPaths.root, "song_cache_lru.tsv"))
                    .also { sharedInstance = it }
            }
        }
    }
}
