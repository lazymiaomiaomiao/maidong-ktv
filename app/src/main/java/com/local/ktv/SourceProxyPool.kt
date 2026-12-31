package com.local.ktv

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.ArrayList
import java.util.Collections
import java.util.HashSet
import java.util.Locale
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 歌曲源取址代理池（出口 IP 轮换）。
 *
 * ## 为什么需要它
 * 源站（e.ac19.cn 与 w345.my / mm.kk456.top / zk.ktv1.top 等为同一后台）
 * 按**出口 IP** 下发试用额度：本机公网 IP 试用耗尽后 do.php 固定返回
 * code=403 请求被拒绝（检测到异常行为），换 device/mac/参数/请求头均无效，
 * 只有换出口 IP 才恢复（干净 IP 的响应里带 limit=2000，可稳定取址）。
 *
 * 本对象自动从公开 HTTP 代理列表里采集候选、用真实 do.php 请求验证并缓存；
 * 取址时按 limit 与最近使用时间轮换代理，403/超时/广告地址的代理自动冷却下沉。
 * 取到的播放地址仍在 CDN 上，下载阶段直连即可（CDN 不校验取址 IP）。
 *
 * ## 接入点
 * [KtvJsBridge.NativeBridge.request] 遇到 e.ac19.cn 的 /music/do.php 时先走
 * [fetchDoPhp]；JS 主路径与 [SongUrlResolver] 原生兜底共用同一条通道，透明生效。
 *
 * ## 免重编配置
 * 在 AppPaths.root/source_proxies.txt 里可追加：
 *   - ip:port           直接作为候选代理（优先于公开列表使用）
 *   - http(s)://...     自定义代理列表订阅地址（每行一个 ip:port）
 * # 开头为注释。
 */
object SourceProxyPool {
    private const val TAG = "SourceProxyPool"
    private const val SDK_KEY = "19042303a8374f67ae3fe1e25c97936f"
    private const val SAVED_FILE = "source_proxies.json"
    private const val BUNDLED_ASSET = "mobile/source_proxies.txt"
    private const val USER_FILE = "source_proxies.txt"
    private const val MAX_POOL = 160
    private const val PROBE_BATCH = 420
    private const val PROBE_WORKERS = 32
    private const val PROBE_TIMEOUT_MS = 4_000
    private const val FEED_TIMEOUT_MS = 3_000
    private const val MAX_FEED_CHARS = 1_200_000
    private const val REFRESH_BUDGET_MS = 45_000L
    private const val HIGH_LIMIT = 100
    private const val MAX_RESPONSE_BYTES = 128 * 1024

    /** 只有这个主入口走代理：其余入口（mm/zk/z/b 等）固定下发广告或封禁，走代理只会浪费代理额度。 */
    private val PROXY_HOSTS = setOf("e.ac19.cn")

    private val DEFAULT_FEEDS = listOf(
        "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
        "https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/http.txt",
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.txt",
        "https://fastly.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
        "https://www.proxy-list.download/api/v1/get?type=http",
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=all",
    )

    private class Entry(
        val host: String,
        val port: Int,
        var limit: Int = 0,
        var okAt: Long = 0L,
        var lastUsedAt: Long = 0L,
        var failCount: Int = 0,
        var cooldownUntil: Long = 0L,
        var successCount: Int = 0,
        /** 未验证时的优先级：2=用户 source_proxies.txt 指定，1=内置种子清单，0=其他。 */
        var priority: Int = 0,
    ) {
        val key: String get() = "$host:$port"
    }

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private val tested = HashSet<String>()
    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false
    @Volatile private var lastProbeAt = 0L
    @Volatile private var lastSaveAt = 0L
    @Volatile private var lastStats: String = "init"
    private var probePool: ExecutorService? = null
    private val refreshing = AtomicBoolean(false)

    /** 在 [SongApiClient.init] 里调用；幂等。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val app = runCatching { context.applicationContext }.getOrNull() ?: context
            appContext = app
            probePool = Executors.newFixedThreadPool(PROBE_WORKERS, ThreadFactory { runnable ->
                Thread(runnable, "ktv-proxy-probe").apply { isDaemon = true }
            })
            runCatching { loadSavedLocked(app) }.onFailure { Log.w(TAG, "load saved proxies failed", it) }
            runCatching { loadBundledLocked(app) }.onFailure { Log.w(TAG, "load bundled proxies failed", it) }
            runCatching { loadUserFileLocked() }.onFailure { Log.w(TAG, "load user proxies failed", it) }
            initialized = true
            lastStats = statsLocked()
            Log.i(TAG, "proxy pool ready: $lastStats")
        }
    }

    fun isInitialized(): Boolean = initialized

    /** 供远程日志/诊断使用的一行状态。 */
    fun statsLine(): String = lastStats

    private fun statsLocked(): String {
        val now = System.currentTimeMillis()
        var ready = 0
        var high = 0
        for (e in entries) {
            if (e.cooldownUntil <= now) {
                ready++
                if (e.limit >= HIGH_LIMIT) high++
            }
        }
        return "total=${entries.size} ready=$ready highLimit=$high"
    }

    /**
     * 通过代理池请求一次 /music/do.php。
     *
     * @return 与 [KtvJsBridge.NativeBridge.request] 相同格式的 status/body JSON；
     *         代理池无可用结果时返回 null，由调用方回退到原来的直连逻辑。
     */
    fun fetchDoPhp(url: String, timeoutMs: Int): String? {
        if (!initialized) return null
        val host = runCatching { URL(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: return null
        if (!PROXY_HOSTS.contains(host)) return null
        val perAttempt = timeoutMs.coerceIn(2_500, 5_000)
        val tried = HashSet<String>()
        var attempts = 0
        while (attempts < 4) {
            val entry = synchronized(lock) { pickProxyLocked(tried) } ?: break
            tried.add(entry.key)
            attempts++
            val result = attempt(entry, url, perAttempt)
            if (result != null) return result
        }
        if (refreshBlocking(url)) {
            attempts = 0
            while (attempts < 3) {
                val entry = synchronized(lock) { pickProxyLocked(tried) } ?: break
                tried.add(entry.key)
                attempts++
                val result = attempt(entry, url, perAttempt)
                if (result != null) return result
            }
        }
        return null
    }

    private fun pickProxyLocked(exclude: Set<String>): Entry? {
        val now = System.currentTimeMillis()
        var best: Entry? = null
        for (e in entries) {
            if (exclude.contains(e.key)) continue
            if (e.cooldownUntil > now) continue
            if (best == null || isBetter(e, best)) best = e
        }
        return best
    }

    private fun isBetter(a: Entry, b: Entry): Boolean {
        // 1) 本次运行/历史验证成功过的代理最优先（按最久未用轮换）。
        val aOk = a.successCount > 0
        val bOk = b.successCount > 0
        if (aOk != bOk) return aOk
        if (aOk) {
            if (a.lastUsedAt != b.lastUsedAt) return a.lastUsedAt < b.lastUsedAt
            return a.okAt > b.okAt
        }
        // 2) 其次优先用户指定的代理与内置种子清单（随包更新的当前可用出口）。
        if (a.priority != b.priority) return a.priority > b.priority
        // 3) 再按失败次数、最久未用排序；高额度优先。
        if (a.failCount != b.failCount) return a.failCount < b.failCount
        val aHigh = a.limit >= HIGH_LIMIT
        val bHigh = b.limit >= HIGH_LIMIT
        if (aHigh != bHigh) return aHigh
        if (a.lastUsedAt != b.lastUsedAt) return a.lastUsedAt < b.lastUsedAt
        if (a.limit != b.limit) return a.limit > b.limit
        return a.okAt > b.okAt
    }

    private fun attempt(entry: Entry, url: String, timeoutMs: Int): String? {
        val fresh = refreshSignedUrl(url)
        val raw = proxyGet(entry.host, entry.port, fresh, timeoutMs)
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        val status = parsed?.optInt("status") ?: 0
        val body = parsed?.optString("body").orEmpty()
        val now = System.currentTimeMillis()
        if (status == 200 && isValidDoBody(body, fresh)) {
            val json = extractJson(body)
            val limit = json?.optInt("limit", 0) ?: 0
            synchronized(lock) {
                entry.okAt = now
                entry.lastUsedAt = now
                entry.failCount = 0
                entry.successCount++
                if (limit > 0) entry.limit = limit
                maybeSaveLocked(false)
            }
            Log.i(TAG, "proxy ok ${entry.key} limit=${if (limit > 0) limit else entry.limit} ${statsLine()}")
            return raw
        }
        val code = jsonCode(body)
        val cooldownMs = when {
            status == 403 || code == 403 -> 8 * 60_000L
            status == 407 -> 24 * 60 * 60_000L
            status == 0 -> 90_000L
            code == 200 -> 4 * 60_000L
            else -> 3 * 60_000L
        }
        synchronized(lock) {
            entry.lastUsedAt = now
            entry.failCount++
            entry.cooldownUntil = now + cooldownMs
            maybeSaveLocked(false)
        }
        Log.w(TAG, "proxy fail ${entry.key} http=$status code=$code -> cooldown ${cooldownMs / 1000}s")
        return null
    }

    private fun jsonCode(body: String): Int =
        extractJson(body)?.optInt("code", 0) ?: 0

    private fun extractJson(body: String): JSONObject? {
        val start = body.indexOf('{')
        if (start < 0) return null
        return runCatching { JSONObject(body.substring(start)) }.getOrNull()
    }

    /** 校验 do.php 响应确实给了本歌的真实 CDN 地址（拦截 403、广告片与错号地址）。 */
    private fun isValidDoBody(body: String, requestUrl: String): Boolean {
        val json = extractJson(body) ?: return false
        if (json.optInt("code") != 200) return false
        val data = json.optString("data")
        if (!data.startsWith("http://") && !data.startsWith("https://")) return false
        val lower = data.lowercase(Locale.ROOT)
        if (lower.contains("wb66") || lower.contains("ai679.cn") || lower.contains("ac16.vip") ||
            lower.contains("my_ad_video") || lower.contains("/ad_files/") || lower.contains("/ad/")) {
            return false
        }
        val dataHost = lower.substringAfter("://").substringBefore("/").substringBefore(":")
        val knownCdn = dataHost == "ktvsky.com" || dataHost.endsWith(".ktvsky.com") ||
            dataHost == "origjoy.com" || dataHost.endsWith(".origjoy.com")
        if (!knownCdn) return false
        val musicNo = Regex("[?&]musicno=([0-9A-Za-z_-]+)").find(requestUrl)?.groupValues?.getOrNull(1)
        if (!musicNo.isNullOrEmpty()) {
            val path = lower.substringBefore('?')
            val name = path.substringAfterLast('/')
            if (name.endsWith(".ts")) {
                val stem = name.substring(0, name.length - 3)
                if (stem.isNotEmpty() && stem != musicNo.lowercase(Locale.ROOT)) return false
            }
        }
        return true
    }

    /**
     * 重新签名 URL 的 time=（源站 time 容差约 90~300 秒，刷新候选代理耗时可能超过它）。
     * 签名规则与 ktv_api.js / SongUrlResolver 一致：md5(参数串 + SDK_KEY)。
     */
    private fun refreshSignedUrl(url: String): String {
        // 签名对象是 do.php 的查询参数串本身（不含 http://host/path?），与 ktv_api.js /
        // SongUrlResolver 的 md5(params + SDK_KEY) 保持一致，否则会得到 SIGN ERROR(20002)。
        val queryAt = url.indexOf('?')
        val signAt = url.indexOf("&sign=")
        if (queryAt < 0 || signAt < queryAt) return url
        val prefix = url.substring(0, queryAt + 1)
        var params = url.substring(queryAt + 1, signAt)
        val ts = (System.currentTimeMillis() / 1000).toString()
        params = params.replace(Regex("(^|&)time=\\d+"), "$1time=$ts")
        return prefix + params + "&sign=" + md5(params + SDK_KEY)
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ─── 代理池刷新 ────────────────────────────────────────────

    private fun refreshBlocking(blueprintUrl: String): Boolean {
        if (!refreshing.compareAndSet(false, true)) {
            val deadline = System.currentTimeMillis() + 25_000L
            while (refreshing.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(150) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
            synchronized(lock) { return pickProxyLocked(emptySet()) != null }
        }
        return try {
            val candidates = collectCandidates()
            if (candidates.isEmpty()) {
                synchronized(lock) { lastStats = statsLocked() }
                return synchronized(lock) { pickProxyLocked(emptySet()) != null }
            }
            val probeUrl = refreshSignedUrl(blueprintUrl)
            val found = probeCandidates(candidates, probeUrl)
            synchronized(lock) {
                for (entry in found) addOrUpdateLocked(entry)
                trimPoolLocked()
                lastStats = statsLocked()
                saveLocked()
            }
            val stats = synchronized(lock) { lastStats }
            Log.i(TAG, "proxy refresh: candidates=${candidates.size} found=${found.size} $stats")
            runCatching { MiliLog.info("PROXY refresh candidates=${candidates.size} found=${found.size} $stats") }
            found.isNotEmpty() || synchronized(lock) { pickProxyLocked(emptySet()) != null }
        } catch (t: Throwable) {
            Log.w(TAG, "proxy refresh failed", t)
            false
        } finally {
            refreshing.set(false)
        }
    }

    private fun collectCandidates(): List<String> {
        val feeds = ArrayList<String>(DEFAULT_FEEDS)
        val candidates = ArrayList<String>()
        val seen = HashSet<String>()
        fun addCandidate(line: String) {
            val clean = line.trim()
            if (clean.isEmpty()) return
            if (isProxyHostPort(clean) && !isPrivateHost(clean.substringBefore(':'))) {
                if (seen.add(clean)) candidates.add(clean)
            }
        }
        // 1) 用户自定义文件：ip:port 直接进候选，http(s):// 行作为额外订阅源。
        val custom = appContext?.let { runCatching { File(AppPaths.root, USER_FILE) }.getOrNull() }
        if (custom != null && custom.isFile && custom.canRead()) {
            runCatching { custom.readText(Charsets.UTF_8) }.getOrNull()?.lineSequence()?.forEach { raw ->
                val line = raw.substringBefore('#').trim()
                if (line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true)) {
                    if (!feeds.contains(line)) feeds.add(line)
                } else if (line.isNotEmpty()) {
                    addCandidate(line)
                }
            }
        }
        // 2) 订阅源（先自定义、后默认）；候选够多就停，避免在不可达源上白等。
        for (feed in feeds) {
            if (candidates.size >= 1_500) break
            if (!feed.startsWith("http://", ignoreCase = true) && !feed.startsWith("https://", ignoreCase = true)) continue
            val lines = fetchFeed(feed)
            if (lines.isNotEmpty()) Log.i(TAG, "proxy feed ${runCatching { URL(feed).host }.getOrNull()} -> ${lines.size}")
            for (line in lines) addCandidate(line)
        }
        // 3) 去掉池里状态良好或仍在冷却的已知地址，避免重复试探。
        val now = System.currentTimeMillis()
        val filtered = ArrayList<String>()
        synchronized(lock) {
            for (c in candidates) {
                if (tested.contains(c)) continue
                val existing = entries.firstOrNull { it.key == c }
                if (existing != null) {
                    if (existing.cooldownUntil > now) { tested.add(c); continue }
                    if (existing.okAt > now - 30 * 60_000L) { tested.add(c); continue }
                }
                filtered.add(c)
            }
            for (c in filtered) tested.add(c)
        }
        Collections.shuffle(filtered, Random())
        if (filtered.size > PROBE_BATCH) return ArrayList(filtered.subList(0, PROBE_BATCH))
        return filtered
    }

    private fun probeCandidates(candidates: List<String>, probeUrl: String): List<Entry> {
        val pool = probePool ?: return emptyList()
        val found = ArrayList<Entry>()
        val deadline = System.currentTimeMillis() + REFRESH_BUDGET_MS
        val completion = ExecutorCompletionService<Entry?>(pool)
        val futures = ArrayList<Future<Entry?>>()
        try {
            for (c in candidates) {
                val host = c.substringBefore(':')
                val port = c.substringAfter(':').toIntOrNull() ?: continue
                val task = Callable<Entry?> { probeOne(host, port, probeUrl) }
                futures.add(completion.submit(task))
            }
            var remaining = futures.size
            while (remaining > 0 && found.size < 6 && System.currentTimeMillis() < deadline) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val future = completion.poll(left, TimeUnit.MILLISECONDS) ?: break
                remaining--
                val entry = runCatching { future.get() }.getOrNull()
                if (entry != null) found.add(entry)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            for (f in futures) {
                if (!f.isDone) f.cancel(true)
            }
        }
        return found
    }

    private fun probeOne(host: String, port: Int, probeUrl: String): Entry? {
        val raw = proxyGet(host, port, probeUrl, PROBE_TIMEOUT_MS)
        val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (parsed.optInt("status") != 200) return null
        val body = parsed.optString("body")
        if (!isValidDoBody(body, probeUrl)) return null
        val json = extractJson(body) ?: return null
        val limit = json.optInt("limit", 0)
        val now = System.currentTimeMillis()
        return Entry(host, port, limit = limit, okAt = now, lastUsedAt = 0L, successCount = 1)
    }

    private fun addOrUpdateLocked(newEntry: Entry) {
        val existing = entries.firstOrNull { it.key == newEntry.key }
        if (existing != null) {
            existing.limit = newEntry.limit
            existing.okAt = newEntry.okAt
            existing.failCount = 0
            existing.cooldownUntil = 0L
            existing.successCount = if (existing.successCount > 0) existing.successCount else 1
        } else {
            entries.add(newEntry)
        }
    }

    private fun trimPoolLocked() {
        if (entries.size <= MAX_POOL) return
        val sorted = ArrayList(entries)
        Collections.sort(sorted, Comparator<Entry> { a, b ->
            val aHigh = if (a.limit >= HIGH_LIMIT) 0 else 1
            val bHigh = if (b.limit >= HIGH_LIMIT) 0 else 1
            if (aHigh != bHigh) return@Comparator aHigh - bHigh
            when {
                a.okAt > b.okAt -> -1
                a.okAt < b.okAt -> 1
                else -> 0
            }
        })
        val keep = HashSet<String>()
        for (i in 0 until MAX_POOL) keep.add(sorted[i].key)
        val it = entries.iterator()
        while (it.hasNext()) {
            if (!keep.contains(it.next().key)) it.remove()
        }
    }

    private fun fetchFeed(feed: String): List<String> {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(feed).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = FEED_TIMEOUT_MS
            connection.readTimeout = FEED_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = connection.responseCode
            if (code < 200 || code >= 300) return emptyList()
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < MAX_FEED_CHARS) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
            parseProxyLines(text)
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun parseProxyLines(text: String): List<String> {
        val result = ArrayList<String>()
        val regex = Regex("^([A-Za-z0-9._-]+):(\\d{1,5})$")
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val m = regex.matchEntire(line.substringBefore(' ')) ?: return@forEach
            val port = m.groupValues[2].toIntOrNull() ?: return@forEach
            if (port in 1..65535) result.add(m.groupValues[1] + ":" + port)
        }
        return result
    }

    private fun isProxyHostPort(line: String): Boolean =
        Regex("^[A-Za-z0-9._-]+:\\d{1,5}$").matches(line)

    /** 过滤明显的内网/本机地址，避免把订阅里的脏行变成对局域网主机的探测。 */
    private fun isPrivateHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val ip = ByteArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v < 0 || v > 255) return false
            ip[i] = v.toByte()
        }
        return try {
            val addr = InetAddress.getByAddress(ip)
            addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isMulticastAddress
        } catch (_: Throwable) {
            true
        }
    }

    // ─── 持久化 ───────────────────────────────────────────────

    private fun loadSavedLocked(app: Context) {
        val file = File(app.filesDir, SAVED_FILE)
        if (!file.isFile) return
        val array = runCatching { JSONArray(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val host = o.optString("h")
            val port = o.optInt("p")
            if (host.isEmpty() || port <= 0 || port > 65535) continue
            val key = "$host:$port"
            if (entries.any { it.key == key }) continue
            entries.add(
                Entry(
                    host, port,
                    limit = o.optInt("limit", 0),
                    okAt = o.optLong("okAt", 0L),
                    lastUsedAt = o.optLong("lastUsedAt", 0L),
                    failCount = o.optInt("fail", 0),
                    cooldownUntil = o.optLong("cooldown", 0L),
                    successCount = o.optInt("success", 0),
                ),
            )
        }
    }

    private fun loadBundledLocked(app: Context) {
        val text = runCatching {
            app.assets.open(BUNDLED_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return
        for (c in parseProxyLines(text)) {
            val existing = entries.firstOrNull { it.key == c }
            if (existing != null) {
                // 随包清单明确把它列为「当前可用」：清除历史失败/冷却，保证优先重试。
                if (existing.priority < 1) existing.priority = 1
                existing.cooldownUntil = 0L
                existing.failCount = 0
                if (existing.limit <= 0) existing.limit = HIGH_LIMIT
            } else {
                entries.add(Entry(c.substringBefore(':'), c.substringAfter(':').toInt(), limit = HIGH_LIMIT, okAt = 1L, priority = 1))
            }
        }
    }

    /** 启动时即读入用户指定的代理（AppPaths.root/source_proxies.txt），优先于内置种子清单尝试。 */
    private fun loadUserFileLocked() {
        val file = runCatching { File(AppPaths.root, USER_FILE) }.getOrNull() ?: return
        if (!file.isFile || !file.canRead()) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        for (raw in text.lineSequence()) {
            val clean = raw.substringBefore('#').trim()
            if (!isProxyHostPort(clean)) continue
            val host = clean.substringBefore(':')
            if (isPrivateHost(host)) continue
            val port = clean.substringAfter(':').toIntOrNull() ?: continue
            if (port !in 1..65535) continue
            val existing = entries.firstOrNull { it.key == clean }
            if (existing != null) {
                existing.priority = 2
                existing.cooldownUntil = 0L
                existing.failCount = 0
                if (existing.limit <= 0) existing.limit = HIGH_LIMIT
            } else {
                entries.add(Entry(host, port, limit = HIGH_LIMIT, okAt = 1L, priority = 2))
            }
        }
    }

    private fun maybeSaveLocked(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < 4_000L) return
        saveLocked()
    }

    private fun saveLocked() {
        lastSaveAt = System.currentTimeMillis()
        val app = appContext ?: return
        runCatching {
            val array = JSONArray()
            for (e in entries) {
                array.put(
                    JSONObject()
                        .put("h", e.host)
                        .put("p", e.port)
                        .put("limit", e.limit)
                        .put("okAt", e.okAt)
                        .put("lastUsedAt", e.lastUsedAt)
                        .put("fail", e.failCount)
                        .put("cooldown", e.cooldownUntil)
                        .put("success", e.successCount),
                )
            }
            File(app.filesDir, SAVED_FILE).writeText(array.toString(), Charsets.UTF_8)
        }.onFailure { Log.w(TAG, "save proxies failed", it) }
    }

    // ─── 经代理的 HTTP GET（明文 HTTP 用 absolute-form 直接发，无需 CONNECT） ───

    private fun proxyGet(host: String, port: Int, url: String, timeoutMs: Int): String {
        var socket: Socket? = null
        return try {
            if (!url.startsWith("http://", ignoreCase = true)) {
                return JSONObject().put("status", 0).put("body", "").put("error", "only http via proxy").toString()
            }
            val target = URL(url)
            val connectTimeout = timeoutMs.coerceIn(1_500, 3_500)
            socket = Socket()
            socket.connect(InetSocketAddress(host, port), connectTimeout)
            socket.soTimeout = timeoutMs.coerceIn(2_000, 9_000)
            val targetPort = if (target.port > 0) target.port else 80
            val hostHeader = if (targetPort == 80) target.host else "${target.host}:$targetPort"
            val path = if (target.query != null) "${target.path}?${target.query}" else target.path
            val absolute = "http://$hostHeader$path"
            val request = "GET $absolute HTTP/1.1\r\nHost: $hostHeader\r\nAccept: */*\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(request.toByteArray(Charsets.UTF_8))
            out.flush()
            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readAsciiLine(input)
            if (statusLine.isNullOrEmpty()) {
                return JSONObject().put("status", 0).put("body", "").put("error", "empty proxy response").toString()
            }
            val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            var contentLength = -1L
            var chunked = false
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                    val value = line.substring(idx + 1).trim()
                    if (name == "content-length") contentLength = value.toLongOrNull() ?: -1L
                    if (name == "transfer-encoding" && value.lowercase(Locale.ROOT).contains("chunked")) chunked = true
                }
            }
            val body = when {
                chunked -> String(readChunkedBody(input), Charsets.UTF_8)
                contentLength >= 0 -> String(readExact(input, contentLength.coerceAtMost(MAX_RESPONSE_BYTES.toLong())), Charsets.UTF_8)
                else -> String(readToEof(input, MAX_RESPONSE_BYTES), Charsets.UTF_8)
            }
            JSONObject().put("status", status).put("body", body).toString()
        } catch (t: Throwable) {
            JSONObject().put("status", 0).put("body", "").put("error", t.message.orEmpty()).toString()
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            if (sb.length > 16 * 1024) return sb.toString()
            sb.append(b.toChar())
        }
    }

    private fun readExact(input: InputStream, length: Long): ByteArray {
        val result = ByteArray(length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        var off = 0
        while (off < result.size) {
            val n = input.read(result, off, result.size - off)
            if (n < 0) break
            off += n
        }
        return if (off == result.size) result else result.copyOf(off)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (out.size() < MAX_RESPONSE_BYTES) {
            val sizeLine = readAsciiLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: 0
            if (size <= 0) break
            out.write(readExact(input, size.toLong().coerceAtMost((MAX_RESPONSE_BYTES - out.size()).toLong())))
            readAsciiLine(input)
        }
        return out.toByteArray()
    }

    private fun readToEof(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < maxBytes) {
            val n = try { input.read(buf) } catch (_: Throwable) { -1 }
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
