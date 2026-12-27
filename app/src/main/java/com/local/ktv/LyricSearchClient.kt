package com.local.ktv

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ln

/**
 * 在线歌词反查 + 实时联想客户端（0 本地存储占用）：
 * - 并行融合三路免费在线源（总耗时约 250~500ms）：
 *   1) QQ 音乐 `SmartBoxCgi`（~110ms，高置信「歌词片段 → 《歌名》」直出）；
 *   2) QQ 音乐 `client_search_cp?t=7`（带歌词全文与命中摘要，自动剔除单字拆词假命中与版权声明）；
 *   3) 网易云网页歌词检索 `type=1006`（~180ms，对中间短词/模糊歌词如「沉默的难过 → 《犯错》」召回极强）。
 *
 * 结合本地 `muse.db` 的 KTV 真实热度与匹配度做加权排序，让热门原唱金曲稳居前列。
 */
object LyricSearchClient {
    private const val TAG = "LyricSearch"
    private const val CONNECT_TIMEOUT_MS = 4_500
    private const val READ_TIMEOUT_MS = 4_500
    private const val PARALLEL_TIMEOUT_MS = 5_500L
    private const val CACHE_TTL_MS = 60_000L
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"

    private val parallelPool = Executors.newFixedThreadPool(3)

    private val smartCacheLock = Any()
    private val smartCache = object : LinkedHashMap<String, Pair<List<SmartSuggestion>, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<List<SmartSuggestion>, Long>>?): Boolean =
            size > 32
    }
    private val qqCacheLock = Any()
    private val qqCache = object : LinkedHashMap<String, Pair<List<Candidate>, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<List<Candidate>, Long>>?): Boolean =
            size > 32
    }
    private val neCacheLock = Any()
    private val neCache = object : LinkedHashMap<String, Pair<List<Candidate>, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<List<Candidate>, Long>>?): Boolean =
            size > 32
    }

    private val NON_SONG_NOISE = listOf(
        "修仙", "爽文", "有声书", "双播", "广播剧", "申论", "曲谱", "吉他谱", "钢琴谱",
        "演唱会", "歌单", "节目", "播客", "相声", "小品",
    )

    private val LOW_PRIORITY_EDITION = listOf(
        "dj", "remix", "氛围版", "变速", "加快版", "降调", "鬼畜", "童声", "广场舞", "串烧", "伴奏", "铃声",
    )

    private val META_OR_COPYRIGHT_MARKERS = listOf(
        "词：", "曲：", "编曲：", "作词", "作曲", "制作人", "出品", "监制", "混音", "母带",
        "录音", "和声", "吉他：", "贝斯：", "鼓：", "弦乐", "版权", "著作权", "未经", "翻唱翻录",
        "op：", "sp：", "op:", "sp:", "发行", "统筹", "企划", "文案", "宣传", "推广", "封面", "美工",
    )

    private val STOP_CHARS = setOf(
        '的', '得', '地', '了', '着', '过', '吗', '呢', '吧', '啊', '呀', '哦', '嗯',
        '我', '你', '他', '她', '它', '们', '是', '在', '有', '和', '与', '就', '都', '也', '很', '这', '那',
    )

    data class Candidate(
        val title: String,
        val normalizedTitle: String,
        val singer: String,
        val snippet: String,
        val onlineScore: Double = 0.0,
        val fromSmartBoxLyric: Boolean = false,
        val onlineRank: Int = 0,
        val exactLyricHit: Boolean = false,
        val fromNetEase: Boolean = false,
    )

    data class SmartSuggestion(
        val hint: String,
        val songTitle: String,
        val isLyric: Boolean,
        val onlineScore: Double,
    )

    /** QQ 音乐 SmartBox 实时联想（输入 2 字以上 ~110ms 返回）。 */
    fun smartSuggest(keyword: String, limit: Int = 10): List<SmartSuggestion> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        synchronized(smartCacheLock) {
            smartCache[q]?.let { (cached, at) ->
                if (now - at < CACHE_TTL_MS && cached.isNotEmpty()) return cached
            }
        }
        val fetched = runCatching { fetchSmartBox(q, limit) }
            .onFailure { Log.w(TAG, "SmartBox suggest failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (fetched.isNotEmpty()) {
            synchronized(smartCacheLock) { smartCache[q] = fetched to System.currentTimeMillis() }
        }
        return fetched
    }

    /** 并行查 QQ t=7 + 网易云 1006，供联想补充与歌曲搜索融合快速召回。 */
    fun searchLyricQuick(keyword: String, limit: Int = 10): List<Candidate> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val fQq = parallelPool.submit(Callable { searchQqCached(q, limit) })
        val fNe = parallelPool.submit(Callable { searchNetEaseCached(q, limit) })
        val qq = runCatching { fQq.get(PARALLEL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        val ne = runCatching { fNe.get(PARALLEL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        return mergeCandidates(emptyList(), qq, ne)
    }

    /**
     * 三源并行综合歌词反查（SmartBox + QQ t=7 + 网易云 1006 同时发起、统一合并）：
     * - 既覆盖「我每天都 → 《犯错》」这类前缀联想；
     * - 也覆盖「出生那年就飘着 → 《晴天》」这类中间词精确命中；
     * - 更覆盖「沉默的难过 → 《犯错》」这类 QQ 拆词漏掉但网易云精准命中的模糊短句！
     */
    fun search(keyword: String, limit: Int = 18): List<Candidate> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()

        val fSmart = parallelPool.submit(Callable {
            smartSuggest(q, 12).filter { it.isLyric && it.songTitle.isNotEmpty() }
        })
        val fQq = parallelPool.submit(Callable { searchQqCached(q, limit) })
        val fNe = parallelPool.submit(Callable { searchNetEaseCached(q, limit) })

        val smartHits = runCatching { fSmart.get(PARALLEL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        val qq = runCatching { fQq.get(PARALLEL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        val ne = runCatching { fNe.get(PARALLEL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())

        return mergeCandidates(smartHits, qq, ne)
    }

    private fun mergeCandidates(
        smartHits: List<SmartSuggestion>,
        qq: List<Candidate>,
        ne: List<Candidate>,
    ): List<Candidate> {
        val merged = LinkedHashMap<String, Candidate>()

        smartHits.forEachIndexed { idx, s ->
            val norm = normalizeTitle(s.songTitle)
            if (norm.isNotEmpty()) {
                val key = norm.lowercase(Locale.ROOT)
                if (key !in merged) {
                    merged[key] = Candidate(
                        title = s.songTitle,
                        normalizedTitle = norm,
                        singer = "",
                        snippet = s.hint,
                        onlineScore = s.onlineScore,
                        fromSmartBoxLyric = true,
                        onlineRank = idx,
                        exactLyricHit = true,
                    )
                }
            }
        }

        for (cand in qq) {
            val titleKey = cand.normalizedTitle.lowercase(Locale.ROOT)
            val fullKey = "$titleKey|${primarySinger(cand.singer).lowercase(Locale.ROOT)}"
            val existingByTitle = merged[titleKey]
            if (existingByTitle != null && existingByTitle.singer.isEmpty() && cand.singer.isNotEmpty()) {
                // 用 QQ t=7 的原唱歌手与摘要补强 SmartBox 条目
                merged[titleKey] = existingByTitle.copy(
                    singer = cand.singer,
                    snippet = existingByTitle.snippet.ifBlank { cand.snippet },
                    exactLyricHit = existingByTitle.exactLyricHit || cand.exactLyricHit,
                )
            } else if (fullKey !in merged) {
                merged[fullKey] = cand
            }
        }

        for (cand in ne) {
            val titleKey = cand.normalizedTitle.lowercase(Locale.ROOT)
            val fullKey = "$titleKey|${primarySinger(cand.singer).lowercase(Locale.ROOT)}"
            // 如果同一歌名已存在但不是精确命中，保留网易云召回的高置信候选一起参与本地热度打分
            if (fullKey !in merged && titleKey !in merged) {
                merged[fullKey] = cand
            } else {
                // 若已有同歌名条目，跨源同时命中可作为高置信加成！
                val targetKey = if (fullKey in merged) fullKey else titleKey
                val prev = merged[targetKey]
                if (prev != null) {
                    merged[targetKey] = prev.copy(
                        onlineScore = prev.onlineScore + 30.0,
                        exactLyricHit = prev.exactLyricHit || cand.onlineRank < 3,
                    )
                }
            }
        }
        return merged.values.toList()
    }

    private fun searchQqCached(keyword: String, limit: Int): List<Candidate> {
        val now = System.currentTimeMillis()
        synchronized(qqCacheLock) {
            qqCache[keyword]?.let { (cached, at) ->
                if (now - at < CACHE_TTL_MS && cached.isNotEmpty()) return cached
            }
        }
        val fetched = runCatching { searchQq(keyword, limit) }
            .onFailure { Log.w(TAG, "QQ lyric search failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (fetched.isNotEmpty()) {
            synchronized(qqCacheLock) { qqCache[keyword] = fetched to System.currentTimeMillis() }
        }
        return fetched
    }

    private fun searchNetEaseCached(keyword: String, limit: Int): List<Candidate> {
        val now = System.currentTimeMillis()
        synchronized(neCacheLock) {
            neCache[keyword]?.let { (cached, at) ->
                if (now - at < CACHE_TTL_MS && cached.isNotEmpty()) return cached
            }
        }
        val fetched = runCatching { searchNetEase(keyword, limit) }
            .onFailure { Log.w(TAG, "NetEase lyric search failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (fetched.isNotEmpty()) {
            synchronized(neCacheLock) { neCache[keyword] = fetched to System.currentTimeMillis() }
        }
        return fetched
    }

    private fun fetchSmartBox(keyword: String, limit: Int): List<SmartSuggestion> {
        val payload = JSONObject().put(
            "req_1",
            JSONObject()
                .put("module", "music.smartboxCgi.SmartBoxCgi")
                .put("method", "GetSmartBoxResult")
                .put(
                    "param",
                    JSONObject()
                        .put("search_id", System.currentTimeMillis().toString())
                        .put("query", keyword)
                        .put("num_per_page", limit.coerceIn(5, 16))
                        .put("page_idx", 0),
                ),
        ).toString()
        val body = httpPost("https://u.y.qq.com/cgi-bin/musicu.fcg", payload, "https://y.qq.com/") ?: return emptyList()
        val items = JSONObject(body)
            .optJSONObject("req_1")
            ?.optJSONObject("data")
            ?.optJSONArray("items")
            ?: return emptyList()

        val out = ArrayList<SmartSuggestion>()
        val seen = HashSet<String>()
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val hint = unescapeHtml(it.optString("hint")).trim()
            if (hint.isEmpty() || isNoiseHint(hint)) continue
            val desc = unescapeHtml(it.optString("description")).trim()
            val labelType = it.optJSONObject("report_info")?.optString("labeltype").orEmpty()
            val songTitle = extractBookTitle(desc)
            val isLyric = labelType == "4" || songTitle.isNotEmpty()
            val score = it.optDouble("score", 0.0).takeIf { !it.isNaN() } ?: 0.0
            val dedupKey = "${hint.lowercase(Locale.ROOT)}|${songTitle.lowercase(Locale.ROOT)}"
            if (!seen.add(dedupKey)) continue
            out.add(SmartSuggestion(hint = hint, songTitle = songTitle, isLyric = isLyric, onlineScore = score))
        }
        return out
    }

    private fun searchQq(keyword: String, limit: Int): List<Candidate> {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
            "?w=$encoded&t=7&p=1&n=${limit.coerceIn(5, 25)}&format=json"
        val body = httpGet(url, "https://y.qq.com/") ?: return emptyList()
        val root = JSONObject(body)
        val list = root.optJSONObject("data")?.optJSONObject("lyric")?.optJSONArray("list")
            ?: return emptyList()
        val results = ArrayList<Candidate>()
        val seen = HashSet<String>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val rawTitle = unescapeHtml(item.optString("songname")).trim()
            if (rawTitle.isEmpty() || isNoiseHint(rawTitle)) continue
            val normTitle = normalizeTitle(rawTitle)
            if (normTitle.isEmpty()) continue
            val singersArr = item.optJSONArray("singer")
            val singerNames = ArrayList<String>()
            if (singersArr != null) {
                for (j in 0 until singersArr.length()) {
                    val name = unescapeHtml(singersArr.optJSONObject(j)?.optString("name").orEmpty()).trim()
                    if (name.isNotEmpty()) singerNames.add(name)
                }
            }
            val singer = singerNames.joinToString("、")
            val dedupKey = "${normTitle.lowercase(Locale.ROOT)}|${primarySinger(singer).lowercase(Locale.ROOT)}"
            if (!seen.add(dedupKey)) continue
            val rawContent = item.optString("content")
            val snippet = extractSnippet(rawContent, keyword)
            val exactHit = isExactPhraseMatch(rawContent, rawTitle, keyword)
            // 丢弃既不含完整短语、连有效摘要也提取不出的纯拆词假命中（如只命中单字「得」）
            if (!exactHit && snippet.isEmpty()) continue
            results.add(
                Candidate(
                    title = rawTitle,
                    normalizedTitle = normTitle,
                    singer = singer,
                    snippet = snippet,
                    onlineScore = (25 - i).coerceAtLeast(1).toDouble(),
                    fromSmartBoxLyric = false,
                    onlineRank = i,
                    exactLyricHit = exactHit,
                ),
            )
        }
        return results
    }

    private fun searchNetEase(keyword: String, limit: Int): List<Candidate> {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://music.163.com/api/search/get/web?s=$encoded&type=1006&limit=${limit.coerceIn(5, 25)}"
        val body = httpGet(url, "https://music.163.com/") ?: return emptyList()
        val root = JSONObject(body)
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val results = ArrayList<Candidate>()
        val seen = HashSet<String>()
        for (i in 0 until songs.length()) {
            val item = songs.optJSONObject(i) ?: continue
            val rawTitle = unescapeHtml(item.optString("name")).trim()
            if (rawTitle.isEmpty() || isNoiseHint(rawTitle)) continue
            val normTitle = normalizeTitle(rawTitle)
            if (normTitle.isEmpty()) continue
            val artists = item.optJSONArray("artists")
            val singerNames = ArrayList<String>()
            if (artists != null) {
                for (j in 0 until artists.length()) {
                    val name = unescapeHtml(artists.optJSONObject(j)?.optString("name").orEmpty()).trim()
                    if (name.isNotEmpty()) singerNames.add(name)
                }
            }
            val singer = singerNames.joinToString("、")
            val dedupKey = "${normTitle.lowercase(Locale.ROOT)}|${primarySinger(singer).lowercase(Locale.ROOT)}"
            if (!seen.add(dedupKey)) continue
            results.add(
                Candidate(
                    title = rawTitle,
                    normalizedTitle = normTitle,
                    singer = singer,
                    snippet = "",
                    onlineScore = (22 - i).coerceAtLeast(1).toDouble(),
                    fromSmartBoxLyric = false,
                    onlineRank = i,
                    exactLyricHit = i < 3,
                    fromNetEase = true,
                ),
            )
        }
        return results
    }

    private fun httpGet(url: String, referer: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPost(url: String, jsonBody: String, referer: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Referer", referer)
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json, */*")
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn?.disconnect()
        }
    }

    // ─── 纯算法辅助方法（JVM 单元测试直接覆盖） ───────────────────────────

    @JvmStatic
    fun extractBookTitle(description: String?): String {
        val text = description?.trim().orEmpty()
        val start = text.indexOf('《')
        val end = text.indexOf('》', start + 1)
        return if (start >= 0 && end > start + 1) text.substring(start + 1, end).trim() else ""
    }

    @JvmStatic
    fun isNoiseHint(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 42) return true
        val lower = raw.lowercase(Locale.ROOT)
        return NON_SONG_NOISE.any { lower.contains(it) }
    }

    @JvmStatic
    fun normalizeTitle(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val stripped = text
            .replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (stripped.isNotEmpty()) stripped else text
    }

    @JvmStatic
    fun primarySinger(singer: String?): String {
        val s = singer?.trim().orEmpty()
        if (s.isEmpty()) return ""
        return s.split('、', '/', ';', ',', '，')
            .firstOrNull { it.isNotBlank() }
            ?.replace(Regex("[（(][^）)]*[）)]"), "")
            ?.trim()
            .orEmpty()
    }

    @JvmStatic
    fun unescapeHtml(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }

    private fun compactText(text: String): String =
        text.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{P}，。！？、；：“”‘’（）()\\[\\]【】·—…]+"), "")

    private fun isMetaOrCopyrightLine(clean: String): Boolean {
        val lower = clean.lowercase(Locale.ROOT)
        if (clean.contains(" - ")) return true
        if (clean.startsWith("「") && clean.endsWith("」") && (clean.contains("许可") || clean.contains("著作权") || clean.contains("版权"))) {
            return true
        }
        return META_OR_COPYRIGHT_MARKERS.any { lower.contains(it) }
    }

    /** 校验歌词正文或歌名是否真正连续包含用户输入的短语（忽略标点空格）。 */
    @JvmStatic
    fun isExactPhraseMatch(rawContent: String?, rawTitle: String?, keyword: String?): Boolean {
        val kwCompact = compactText(keyword.orEmpty())
        if (kwCompact.isEmpty()) return false
        val titleCompact = compactText(rawTitle.orEmpty())
        if (titleCompact.contains(kwCompact)) return true
        if (rawContent.isNullOrBlank()) return false
        val plain = unescapeHtml(rawContent)
            .replace(Regex("</?em>", RegexOption.IGNORE_CASE), "")
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
        return compactText(plain).contains(kwCompact)
    }

    /**
     * 从 QQ 音乐歌词全文里精准提取命中行：
     * 1) 过滤所有词/曲/编曲/版权免责声明（绝不出现「未经著作权人许可…」）；
     * 2) 优先选择真正连续包含查询短语的行；
     * 3) 其次选择同一行内命中 ≥2 个有效实词字（剔除「的/得/地/了/我/你」等单虚词）的行；
     * 4) 若仅靠单个虚词拆字命中，返回空串（不误导用户）。
     */
    @JvmStatic
    fun extractSnippet(rawContent: String?, keyword: String?): String {
        if (rawContent.isNullOrBlank()) return ""
        val normalized = unescapeHtml(rawContent)
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\r\n", "\n")
        val rawLines = normalized.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (rawLines.isEmpty()) return ""

        fun cleanLine(line: String): String =
            line.replace(Regex("</?em>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim()

        val kwCompact = compactText(keyword.orEmpty())
        val contentChars = kwCompact.filter { it !in STOP_CHARS }.toSet()

        // 1) 优先：非元信息行中，真正连续包含完整短语（去标点空格后）
        var hitIndex = if (kwCompact.isNotEmpty()) {
            rawLines.indexOfFirst { line ->
                val clean = cleanLine(line)
                !isMetaOrCopyrightLine(clean) && compactText(clean).contains(kwCompact)
            }
        } else -1

        // 2) 其次：跨相邻两行拼接包含完整短语（例如歌词刚好在两行交界处断开）
        if (hitIndex < 0 && kwCompact.length >= 3) {
            for (i in 0 until rawLines.size - 1) {
                val c1 = cleanLine(rawLines[i])
                val c2 = cleanLine(rawLines[i + 1])
                if (isMetaOrCopyrightLine(c1) || isMetaOrCopyrightLine(c2)) continue
                if (compactText(c1 + c2).contains(kwCompact)) {
                    hitIndex = i
                    break
                }
            }
        }

        // 3) 再次：带 <em> 高亮且同一行内命中 ≥2 个实词字（拒绝只靠单字「得/的」拆词的假命中！）
        if (hitIndex < 0 && contentChars.size >= 2) {
            var bestIdx = -1
            var bestOverlap = 0
            rawLines.forEachIndexed { idx, line ->
                val clean = cleanLine(line)
                if (isMetaOrCopyrightLine(clean)) return@forEachIndexed
                val overlap = contentChars.count { ch -> clean.lowercase(Locale.ROOT).indexOf(ch) >= 0 }
                val threshold = if (contentChars.size >= 4) 3 else 2
                if (overlap >= threshold && overlap > bestOverlap) {
                    bestOverlap = overlap
                    bestIdx = idx
                }
            }
            hitIndex = bestIdx
        }

        if (hitIndex < 0) return ""

        val first = cleanLine(rawLines[hitIndex])
        val next = rawLines.getOrNull(hitIndex + 1)?.let(::cleanLine)
            ?.takeIf { !isMetaOrCopyrightLine(it) }.orEmpty()
        val combined = if (first.length < 22 && next.isNotEmpty()) "$first，$next" else first
        return if (combined.length > 46) combined.take(45) + "…" else combined
    }

    @JvmStatic
    fun hotnessWeight(localHotScore: Int, onlineScore: Double = 0.0): Int {
        val localPart = (ln(1.0 + localHotScore.coerceAtLeast(0).toDouble()) * 52.0).toInt().coerceAtMost(660)
        val onlinePart = (ln(1.0 + onlineScore.coerceAtLeast(0.0)) * 22.0).toInt().coerceAtMost(150)
        return localPart + onlinePart
    }

    @JvmStatic
    fun scoreLocalMatch(
        candidate: Candidate,
        songTitle: String?,
        songSinger: String?,
        hotScore: Int,
        query: String = "",
    ): Int {
        val localNorm = normalizeTitle(songTitle).lowercase(Locale.ROOT)
        val candNorm = candidate.normalizedTitle.lowercase(Locale.ROOT)
        if (localNorm.isEmpty() || candNorm.isEmpty()) return 0

        val titleMatchScore = when {
            localNorm == candNorm -> 660
            localNorm.startsWith(candNorm) || candNorm.startsWith(localNorm) -> 360
            localNorm.contains(candNorm) -> 180
            else -> return 0
        }

        val localSinger = songSinger?.lowercase(Locale.ROOT).orEmpty()
        val rawTitleLower = songTitle?.lowercase(Locale.ROOT).orEmpty()
        val candPrimary = primarySinger(candidate.singer).lowercase(Locale.ROOT)
        val singerMatchScore = when {
            candPrimary.isNotEmpty() && localSinger.contains(candPrimary) -> 360
            candPrimary.isNotEmpty() && rawTitleLower.contains(candPrimary) -> 220
            candPrimary.isEmpty() || candidate.fromNetEase -> 160
            else -> 0
        }

        val smartBoxBonus = if (candidate.fromSmartBoxLyric) 280 else 0
        val exactHitBonus = if (candidate.exactLyricHit) 220 else -120
        val snippetMatchBonus = if (query.isNotBlank() && compactText(candidate.snippet).contains(compactText(query))) 160 else 0
        val rankBonus = (90 - candidate.onlineRank * 6).coerceAtLeast(0)
        val hdBonus = if (rawTitleLower.contains("hd")) 30 else 0

        val queryLower = query.lowercase(Locale.ROOT)
        val editionPenalty = if (
            LOW_PRIORITY_EDITION.any { rawTitleLower.contains(it) && !queryLower.contains(it) }
        ) -260 else 0
        val coverPenalty = if (
            (rawTitleLower.contains("cover") || rawTitleLower.contains("翻唱")) &&
            !queryLower.contains("cover") && !queryLower.contains("翻唱")
        ) -120 else 0

        val hotScoreWeighted = hotnessWeight(hotScore, candidate.onlineScore)
        return (titleMatchScore + singerMatchScore + smartBoxBonus + exactHitBonus + snippetMatchBonus +
            rankBonus + hdBonus + editionPenalty + coverPenalty + hotScoreWeighted).coerceAtLeast(1)
    }

    @JvmStatic
    fun scoreSongQueryMatch(
        query: String?,
        songTitle: String?,
        songSinger: String?,
        hotScore: Int,
        pinyin: String? = null,
    ): Int {
        val q = query?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val titleNorm = normalizeTitle(songTitle).lowercase(Locale.ROOT)
        val rawTitle = songTitle?.lowercase(Locale.ROOT).orEmpty()
        val singer = songSinger?.lowercase(Locale.ROOT).orEmpty()
        val py = pinyin?.lowercase(Locale.ROOT).orEmpty()

        val matchScore = when {
            q.isEmpty() -> 0
            titleNorm == q || rawTitle == q -> 740
            titleNorm.startsWith(q) || rawTitle.startsWith(q) -> 520
            py == q -> 480
            py.startsWith(q) -> 380
            titleNorm.contains(q) -> 300
            singer == q -> 440
            singer.contains(q) -> 260
            else -> 100
        }
        val hdBonus = if (rawTitle.contains("hd")) 30 else 0
        val editionPenalty = if (
            LOW_PRIORITY_EDITION.any { rawTitle.contains(it) && !q.contains(it) }
        ) -220 else 0
        return matchScore + hdBonus + editionPenalty + hotnessWeight(hotScore, 0.0)
    }

    @JvmStatic
    fun scoreLyricHitForUnified(
        candidate: Candidate,
        songTitle: String?,
        songSinger: String?,
        hotScore: Int,
        query: String,
    ): Int {
        val localNorm = normalizeTitle(songTitle).lowercase(Locale.ROOT)
        val candNorm = candidate.normalizedTitle.lowercase(Locale.ROOT)
        if (localNorm.isEmpty() || candNorm.isEmpty()) return 0
        val exactTitle = localNorm == candNorm
        val localSinger = songSinger?.lowercase(Locale.ROOT).orEmpty()
        val candPrimary = primarySinger(candidate.singer).lowercase(Locale.ROOT)
        val exactSinger = candPrimary.isNotEmpty() && localSinger.contains(candPrimary)
        val hasQueryInSnippet = query.isNotBlank() && compactText(candidate.snippet).contains(compactText(query))

        val base = when {
            candidate.fromSmartBoxLyric && exactTitle -> 760
            exactTitle && exactSinger && (hasQueryInSnippet || candidate.exactLyricHit) -> 680
            exactTitle && (hasQueryInSnippet || candidate.exactLyricHit || candidate.fromNetEase) -> 600
            exactTitle -> 420
            else -> 240
        }
        val hdBonus = if (songTitle?.contains("HD", ignoreCase = true) == true) 30 else 0
        val rawLower = songTitle?.lowercase(Locale.ROOT).orEmpty()
        val queryLower = query.lowercase(Locale.ROOT)
        val editionPenalty = if (
            LOW_PRIORITY_EDITION.any { rawLower.contains(it) && !queryLower.contains(it) }
        ) -260 else 0
        return (base + hdBonus + editionPenalty + hotnessWeight(hotScore, candidate.onlineScore)).coerceAtLeast(1)
    }
}
