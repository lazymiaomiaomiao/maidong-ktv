package com.local.ktv

import java.net.URI
import java.util.Locale

/**
 * 歌曲播放地址可信度校验：
 * 拦截已知广告/演示替换片域名（wb66.cn、*.ac16.vip、*.r2.dev 等），
 * 以及 .ts 文件名与点歌编号不一致的替换流。
 */
object AdVideoFilter {
    private val BLOCKED_HOST_SUFFIXES = listOf(
        "ac16.vip",
        "ai679.cn",
        "wb66.cn",
        "r2.dev",
    )

    private val BLOCKED_PATH_MARKERS = listOf(
        "/ad/",
        "/ad_files/",
        "my_ad_video",
        "demo",
    )

    @JvmStatic
    fun isTrustedSongUrl(url: String?, musicNo: String?): Boolean {
        val raw = url?.trim() ?: return false
        if (raw.isEmpty()) return false
        val lower = raw.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false

        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        if (BLOCKED_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }) return false
        if (host.contains("wb66")) return false

        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (BLOCKED_PATH_MARKERS.any { path.contains(it) }) return false

        val fileName = path.substringAfterLast('/', "")
        if (fileName.endsWith(".ts")) {
            val expected = musicNo?.trim().orEmpty()
            val stem = fileName.removeSuffix(".ts")
            if (stem.isEmpty()) return false
            if (expected.isNotEmpty() && !stem.equals(expected, ignoreCase = true)) {
                return false
            }
        }
        return true
    }
}
