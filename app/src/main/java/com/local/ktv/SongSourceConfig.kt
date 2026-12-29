package com.local.ktv

import java.io.File

/**
 * 歌曲源池配置（单一真源，同时供 JS 桥与原生兜底解析器复用）。
 *
 * 规则：
 * 1. 内置多源池按当前实测可用性与历史稳定度排序，运行时由 KtvApi / SongUrlResolver
 *    自动把成功源置顶、失败/广告源沉底。
 * 2. 支持在 `/storage/emulated/0/MaidongKTV/song_sources.txt` 中追加自定义源
 *    （每行一个 `http://` 或 `https://` 地址，`#` 开头为注释），自定义源优先级最高，
 *    方便日后无需重编 APK 即可扩充或切换备用源。
 */
object SongSourceConfig {
    private const val CUSTOM_SOURCES_FILENAME = "song_sources.txt"

    @JvmField
    val DEFAULT_HOSTS: List<String> = listOf(
        "http://e.ac19.cn",
        "http://w345.my",
        "http://desktok.top",
        "http://zk.ktv1.top:6677",
        "http://w.w345.my",
        "http://mm.kk456.top",
        "http://b.sktv.top",
        "http://z.w345.my",
    )

    @JvmStatic
    fun customSourcesFile(): File = File(AppPaths.root, CUSTOM_SOURCES_FILENAME)

    @JvmStatic
    fun effectiveHosts(customFile: File? = runCatching { customSourcesFile() }.getOrNull()): List<String> {
        val custom = if (customFile != null && customFile.isFile && customFile.canRead()) {
            runCatching { parseHosts(customFile.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return mergeHosts(custom, DEFAULT_HOSTS)
    }

    @JvmStatic
    fun parseHosts(rawText: String?): List<String> {
        if (rawText.isNullOrBlank()) return emptyList()
        val result = ArrayList<String>()
        rawText.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore('#').trim().trimEnd('/')
            if (line.startsWith("http://", ignoreCase = true) ||
                line.startsWith("https://", ignoreCase = true)
            ) {
                if (line.length > 10 && !line.contains(' ') && !result.contains(line)) {
                    result += line
                }
            }
        }
        return result
    }

    @JvmStatic
    fun mergeHosts(preferred: List<String>, defaults: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        preferred.forEach { host ->
            val clean = host.trim().trimEnd('/')
            if (clean.isNotEmpty()) seen.add(clean)
        }
        defaults.forEach { host ->
            val clean = host.trim().trimEnd('/')
            if (clean.isNotEmpty()) seen.add(clean)
        }
        return seen.toList()
    }
}
