package com.local.ktv

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.Locale

class MuseDatabase @JvmOverloads constructor(initialSourceFile: File? = null) {
    private var sourceFile: File? = initialSourceFile
    private var database: SQLiteDatabase? = null
    private var available = false
    private var cdnPath = DEFAULT_CDN_PATH

    fun open(): Boolean {
        if (database != null) return isAvailable()
        val file = (sourceFile?.takeIf { it.exists() } ?: findDatabaseFile()) ?: return false
        sourceFile = file
        available = runCatching {
            database = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            database?.isOpen == true
        }.onFailure { Log.e(TAG, "打开曲库数据库失败: ${file.absolutePath}", it) }.getOrDefault(false)
        if (available) cdnPath = readCdnPath()
        return available
    }

    fun close() {
        runCatching { database?.close() }
        database = null
        available = false
        cdnPath = DEFAULT_CDN_PATH
    }

    fun isAvailable(): Boolean = available && database?.isOpen == true

    fun dbFile(): File? = sourceFile

    fun songCount(): Int = count("SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL")

    fun singerCount(): Int = count("SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != ''")

    fun getCloudUrl(musicno: String): String? {
        // 官方曲库无 cloud_url 冗余列；歌曲下载地址由 JS 桥(w.w345.my)实时解析。
        return null
    }

    fun searchSongs(keyword: String?, offset: Int, limit: Int, language: String? = null): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return mutableListOf()
        val args = mutableListOf<String>()
        // 中文子串搜索限制在最热 3 万首内扫描，避免整张 71 万行表被随机读拖死（电视端）。
        val condition = if (query.any { it.code >= 128 }) chineseSearchCondition(query, args, "s.")
            else songKeywordCondition(query, args, tableAlias = "s.")
        val languageCondition = if (!language.isNullOrEmpty() && language != "全部") {
            args += language
            " AND s.lang=?"
        } else {
            ""
        }
        args += limit.toString()
        args += offset.toString()
        return songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL " +
                "AND $condition$languageCondition " +
                // 不要在这里追加 s.name ASC：排序项一旦超出 idx_rec_score 复合索引，
                // 71 万行中文 LIKE 会退化成全表扫描 + 临时 B-Tree 排序（在电视上可卡数分钟，
                // 并占住唯一 SQLite 连接导致后续搜歌/联想全部排队超时）。
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            args.toTypedArray(),
        )
    }

    /**
     * 走 `songs.idx_name_trim_1_rec_score_-1_local_hot_score_-1_hot_score_-1` B-Tree 索引的毫秒级查歌：
     * 避免对 67 万行做中文 `LIKE '%..%'` 全表扫描（单次查询从 ~1200ms 降至 <2ms）。
     */
    fun findSongsByTitleFast(title: String?, limit: Int = 8): MutableList<Song> {
        val raw = title?.trim().orEmpty()
        if (raw.isEmpty()) return mutableListOf()
        val trimmed = raw.replace(Regex("[\\s\\p{P}，。！？、；：“”‘’（）()\\[\\]【】]+"), "")
        val queryKey = if (trimmed.isNotEmpty()) trimmed else raw
        val escaped = queryKey
            .replace("[", "[[]")
            .replace("*", "[*]")
            .replace("?", "[?]")
        val pattern = "$escaped*"
        val hits = songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.name_trim GLOB ? " +
                "$RECOMMEND_ORDER LIMIT ?",
            arrayOf(pattern, limit.toString()),
        )
        if (hits.isNotEmpty() || queryKey == raw) return hits
        val rawEscaped = raw
            .replace("[", "[[]")
            .replace("*", "[*]")
            .replace("?", "[?]")
        return songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.name_trim GLOB ? " +
                "$RECOMMEND_ORDER LIMIT ?",
            arrayOf("$rawEscaped*", limit.toString()),
        )
    }

    fun searchSongCount(keyword: String?, language: String? = null): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return 0
        val args = mutableListOf<String>()
        val condition = if (query.any { it.code >= 128 }) chineseSearchCondition(query, args, "s.")
            else songKeywordCondition(query, args, tableAlias = "s.")
        val languageCondition = if (!language.isNullOrEmpty() && language != "全部") {
            args += language
            " AND s.lang=?"
        } else {
            ""
        }
        // 命中数达上限即提前终止扫描,避免为分页显示对整个歌曲表做完整 COUNT。
        args += SEARCH_COUNT_CAP.toString()
        return count(
            "SELECT COUNT(*) FROM (SELECT 1 FROM songs s WHERE s.deleted_at IS NULL " +
                "AND $condition$languageCondition LIMIT ?)",
            args.toTypedArray(),
        )
    }

    fun searchSongsBySingerKeyword(keyword: String?, offset: Int, limit: Int): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return mutableListOf()
        val ids = findSingerIds(query, 30)
        val direct = if (ids.isEmpty()) {
            mutableListOf()
        } else {
            val placeholders = ids.joinToString(",") { "?" }
            songs(
                "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.id IN (" +
                    "SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders)) " +
                    "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
                (ids + limit.toString() + offset.toString()).toTypedArray(),
            )
        }
        if (direct.size >= limit) return direct
        // 部分歌手（如周杰伦）因版权原因主要以「（Cover：周杰伦）」形式入库且歌手列为佚名，
        // 当直连曲目不足一页时自动衔接 Cover 曲目并支持完整翻页。
        val directCount = if (offset == 0) direct.size else searchSongsBySingerKeywordCount(query)
        val coverOffset = (offset - directCount).coerceAtLeast(0)
        val remaining = limit - direct.size
        if (remaining <= 0) return direct
        val coverArgs = mutableListOf("%Cover%$query%")
        val excludeClause = if (ids.isEmpty()) {
            ""
        } else {
            val placeholders = ids.joinToString(",") { "?" }
            coverArgs += ids
            " AND s.id NOT IN (SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders))"
        }
        coverArgs += remaining.toString()
        coverArgs += coverOffset.toString()
        val covers = songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.name LIKE ?$excludeClause " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            coverArgs.toTypedArray(),
        )
        direct += covers
        return direct
    }

    fun searchSongsBySingerKeywordCount(keyword: String?): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return 0
        val ids = findSingerIds(query, 30)
        if (ids.isEmpty()) return 0
        val placeholders = ids.joinToString(",") { "?" }
        return count(
            "SELECT COUNT(*) FROM (SELECT 1 FROM songs s WHERE s.deleted_at IS NULL " +
                "AND s.id IN (SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders)) " +
                "LIMIT ?)",
            (ids + SEARCH_COUNT_CAP.toString()).toTypedArray(),
        )
    }

    fun searchSingers(
        keyword: String?,
        area: String?,
        type: String?,
        offset: Int,
        limit: Int,
    ): MutableList<Array<String?>> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return singers(area, type, offset, limit)
        val args = mutableListOf<String>()
        val condition = textKeywordCondition(query, "", listOf("name", "name_cap", "name_full", "name_trim"), args)
        val filters = StringBuilder()
        if (!area.isNullOrEmpty()) {
            filters.append(" AND area=?")
            args += area
        }
        if (!type.isNullOrEmpty()) {
            filters.append(" AND type=?")
            args += type
        }
        args += limit.toString()
        args += offset.toString()
        return rows(
            "SELECT id, name, type, area, hot_score, image FROM singers " +
                "WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' AND $condition$filters " +
                "ORDER BY local_hot_score DESC, hot_score DESC, name ASC LIMIT ? OFFSET ?",
            args.toTypedArray(),
        ) { cursor ->
            arrayOf(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getInt(4).toString(), resolveSingerImageUrl(cursor.getString(5)),
            )
        }
    }

    fun searchSingerCount(keyword: String?, area: String?, type: String?): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return singerCount(area, type)
        val args = mutableListOf<String>()
        val condition = textKeywordCondition(query, "", listOf("name", "name_cap", "name_full", "name_trim"), args)
        val filters = StringBuilder()
        if (!area.isNullOrEmpty()) {
            filters.append(" AND area=?")
            args += area
        }
        if (!type.isNullOrEmpty()) {
            filters.append(" AND type=?")
            args += type
        }
        return count(
            "SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' " +
                "AND $condition$filters",
            args.toTypedArray(),
        )
    }

    fun hotSongs(offset: Int, limit: Int): MutableList<Song> = songs(
        "$SONG_SELECT WHERE s.deleted_at IS NULL $RECOMMEND_ORDER LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
    )

    fun hdSongs(offset: Int, limit: Int): MutableList<Song> = songs(
        "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.name LIKE '%(HD)%' " +
            "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
    )

    fun quickSongs(limit: Int): MutableList<Song> = songs(
        "$SONG_SELECT WHERE s.deleted_at IS NULL LIMIT ?",
        arrayOf(limit.toString()),
    )

    fun songsByLanguage(language: String?, offset: Int, limit: Int): MutableList<Song> {
        if (language.isNullOrEmpty() || language == "全部") return hotSongs(offset, limit)
        return songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.lang=? $RECOMMEND_ORDER LIMIT ? OFFSET ?",
            arrayOf(language, limit.toString(), offset.toString()),
        )
    }

    fun countByLanguage(language: String?): Int = if (language.isNullOrEmpty() || language == "全部") {
        songCount()
    } else {
        count(
            "SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL AND lang=?",
            arrayOf(language),
        )
    }

    fun songsByWordCount(wordCount: Int, offset: Int, limit: Int): MutableList<Song> {
        if (wordCount <= 0) return hotSongs(offset, limit)
        val condition = if (wordCount >= 6) "s.name_len >= 6" else "s.name_len = $wordCount"
        return songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND $condition $RECOMMEND_ORDER LIMIT ? OFFSET ?",
            pageArgs(limit, offset),
        )
    }

    fun countByWordCount(wordCount: Int): Int {
        if (wordCount <= 0) return songCount()
        val condition = if (wordCount >= 6) "name_len >= 6" else "name_len = $wordCount"
        return count("SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL AND $condition")
    }

    fun languages(): MutableList<String> = stringRows(
        "SELECT name FROM song_langs WHERE deleted_at IS NULL ORDER BY sort_no ASC",
    )

    fun singers(area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val args = mutableListOf<String>()
        val sql = StringBuilder(
            "SELECT id, name, type, area, hot_score, image FROM singers " +
                "WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' ",
        )
        appendSingerFilters(sql, args, area, type)
        sql.append("ORDER BY local_hot_score DESC, hot_score DESC, name ASC LIMIT ? OFFSET ?")
        args += limit.toString()
        args += offset.toString()
        return rows(sql.toString(), args.toTypedArray()) { cursor ->
            arrayOf(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getInt(4).toString(), resolveSingerImageUrl(cursor.getString(5)),
            )
        }
    }

    fun singerCount(area: String?, type: String?): Int {
        val args = mutableListOf<String>()
        val sql = StringBuilder(
            "SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' ",
        )
        appendSingerFilters(sql, args, area, type)
        return count(sql.toString(), args.toTypedArray())
    }

    /** 按精确歌手名批量取歌手信息（同名多行时按热度降序，优先主歌手档案）。 */
    fun singersByExactNames(names: List<String>): MutableList<Array<String?>> {
        val clean = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return mutableListOf()
        val placeholders = clean.joinToString(",") { "?" }
        return rows(
            "SELECT id, name, type, area, hot_score, image FROM singers " +
                "WHERE deleted_at IS NULL AND name IN ($placeholders) " +
                "ORDER BY local_hot_score DESC, hot_score DESC",
            clean.toTypedArray(),
        ) { cursor ->
            arrayOf(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getInt(4).toString(), resolveSingerImageUrl(cursor.getString(5)),
            )
        }
    }

    fun songsBySinger(singerId: String, offset: Int, limit: Int): MutableList<Song> = songs(
        "$SONG_SELECT INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
            "WHERE ssr.singer_id=? AND s.deleted_at IS NULL " +
            "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
        arrayOf(singerId, limit.toString(), offset.toString()),
    )

    /**
     * 手机端点击推荐歌手时查询该歌手全部曲目：
     * 1. 自动合并同名歌手多行档案（如王菲/张杰在 singers 表存在多条同名记录）；
     * 2. 当直接关联曲目不足一页时（如周杰伦直连仅 2 首，其余 150+ 首以 `（Cover：周杰伦）` 入库），
     *    无缝补充 Cover 曲目并支持完整翻页；对直连曲目充足的歌手零额外扫描开销。
     */
    fun songsBySingerWithCovers(
        singerId: String,
        singerName: String?,
        offset: Int,
        limit: Int,
    ): MutableList<Song> {
        val cleanName = singerName?.trim().orEmpty()
        if (cleanName.isEmpty()) return songsBySinger(singerId, offset, limit)
        val sameNameIds = stringRows(
            "SELECT id FROM singers WHERE deleted_at IS NULL AND name=?",
            arrayOf(cleanName),
        )
        val allIds = LinkedHashSet<String>().apply {
            if (singerId.isNotBlank()) add(singerId)
            addAll(sameNameIds)
        }.toList()
        val placeholders = allIds.joinToString(",") { "?" }
        val direct = if (allIds.isEmpty()) {
            mutableListOf()
        } else {
            songs(
                "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.id IN (" +
                    "SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders)) " +
                    "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
                (allIds + limit.toString() + offset.toString()).toTypedArray(),
            )
        }
        if (direct.size >= limit) return direct
        val directCount = if (offset == 0) {
            direct.size
        } else if (allIds.isEmpty()) {
            0
        } else {
            count(
                "SELECT COUNT(*) FROM songs s WHERE s.deleted_at IS NULL AND s.id IN (" +
                    "SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders))",
                allIds.toTypedArray(),
            )
        }
        val coverOffset = (offset - directCount).coerceAtLeast(0)
        val remaining = limit - direct.size
        if (remaining <= 0) return direct
        val coverArgs = mutableListOf("%Cover%$cleanName%")
        val excludeClause = if (allIds.isEmpty()) {
            ""
        } else {
            coverArgs += allIds
            " AND s.id NOT IN (SELECT song_id FROM song_singer_relations WHERE singer_id IN ($placeholders))"
        }
        coverArgs += remaining.toString()
        coverArgs += coverOffset.toString()
        val covers = songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.name LIKE ?$excludeClause " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            coverArgs.toTypedArray(),
        )
        direct += covers
        return direct
    }

    fun countSongsBySinger(singerId: String): Int = count(
        "SELECT COUNT(*) FROM song_singer_relations ssr INNER JOIN songs s ON s.id=ssr.song_id " +
            "WHERE ssr.singer_id=? AND s.deleted_at IS NULL",
        arrayOf(singerId),
    )

    fun searchSongsBySinger(
        singerId: String,
        keyword: String?,
        offset: Int,
        limit: Int,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return songsBySinger(singerId, offset, limit)
        val args = mutableListOf(singerId)
        val condition = songKeywordCondition(query, args)
        args += limit.toString()
        args += offset.toString()
        return songs(
            "$SONG_SELECT INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
                "WHERE ssr.singer_id=? AND s.deleted_at IS NULL AND $condition " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            args.toTypedArray(),
        )
    }

    fun countSearchSongsBySinger(singerId: String, keyword: String?): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return countSongsBySinger(singerId)
        val args = mutableListOf(singerId)
        val condition = songKeywordCondition(query, args)
        return count(
            "SELECT COUNT(*) FROM songs s INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
                "WHERE ssr.singer_id=? AND s.deleted_at IS NULL AND $condition",
            args.toTypedArray(),
        )
    }

    fun songsBySingerName(singerName: String, offset: Int, limit: Int): MutableList<Song> {
        val pattern = "%$singerName%"
        return songs(
            "$SONG_SELECT WHERE s.deleted_at IS NULL " +
                "AND s.id IN (SELECT ssr.song_id FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON ssr.singer_id=sg.id WHERE sg.name LIKE ?) " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            arrayOf(pattern, limit.toString(), offset.toString()),
        )
    }

    fun countSongsBySingerName(singerName: String): Int {
        val pattern = "%$singerName%"
        return count(
            "SELECT COUNT(*) FROM songs s WHERE s.deleted_at IS NULL " +
                "AND s.id IN (SELECT ssr.song_id FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON ssr.singer_id=sg.id WHERE sg.name LIKE ?)",
            arrayOf(pattern),
        )
    }

    fun playlists(offset: Int, limit: Int): MutableList<Array<String?>> = rows(
        "SELECT id, name, song_count, hot_score FROM playlists WHERE deleted_at IS NULL " +
            "ORDER BY hot_score DESC LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
    ) { cursor ->
        arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getLong(3).toString())
    }

    fun rankPlaylists(): MutableList<Array<String?>> = rows(
        "SELECT id, name, rank_type, song_count FROM playlists " +
            "WHERE deleted_at IS NULL AND type=2 " +
            "ORDER BY CASE WHEN rank_type IS NULL THEN 1 ELSE 0 END, rank_type ASC, rec_score DESC",
    ) { cursor ->
        arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getInt(3).toString())
    }

    fun rankSongs(playlistId: String, offset: Int, limit: Int): MutableList<Song> =
        songsInPlaylist(playlistId, offset, limit)

    fun rankSongCount(playlistId: String): Int = count(
        "SELECT COUNT(*) FROM playlist_songs ps INNER JOIN songs s ON s.id=ps.song_id " +
            "WHERE ps.playlist_id=? AND s.deleted_at IS NULL",
        arrayOf(playlistId),
    )

    fun playlistSongCount(playlistId: String): Int = rankSongCount(playlistId)

    fun categoryPlaylists(keyword: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val query = keyword?.trim().orEmpty()
        val args = mutableListOf<String>()
        val searchCondition = if (query.isEmpty()) {
            ""
        } else {
            " AND " + textKeywordCondition(query, "", listOf("name", "name_cap", "name_full"), args)
        }
        args += limit.toString()
        args += offset.toString()
        return rows(
            "SELECT id, name, song_count, image FROM playlists " +
                "WHERE deleted_at IS NULL AND type=1$searchCondition " +
                "ORDER BY CASE WHEN rec_score IS NULL THEN 1 ELSE 0 END, rec_score DESC, hot_score DESC " +
                "LIMIT ? OFFSET ?",
            args.toTypedArray(),
        ) { cursor ->
            arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getString(3))
        }
    }

    fun categoryPlaylistCount(keyword: String?): Int {
        val query = keyword?.trim().orEmpty()
        val args = mutableListOf<String>()
        val searchCondition = if (query.isEmpty()) {
            ""
        } else {
            " AND " + textKeywordCondition(query, "", listOf("name", "name_cap", "name_full"), args)
        }
        return count(
            "SELECT COUNT(*) FROM playlists WHERE deleted_at IS NULL AND type=1$searchCondition",
            args.toTypedArray(),
        )
    }

    /** 读取 tag_groups 标签组(如"戏曲")的 tags 名称列表, 保持组内配置顺序。 */
    private fun tagGroupPlaylistNames(groupName: String?): List<String> {
        if (groupName.isNullOrBlank()) return emptyList()
        val tagsJson = rows(
            "SELECT tags FROM tag_groups WHERE deleted_at IS NULL AND name=? AND type=1 " +
                "ORDER BY sort_no LIMIT 1",
            arrayOf(groupName),
        ) { it.getString(0) }.firstOrNull() ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(tagsJson)
            (0 until arr.length()).mapNotNull { index ->
                arr.optString(index).takeIf { it.isNotEmpty() }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 标签组内歌单(如"戏曲"→黄梅戏/京剧/粤剧…type=3 剧种歌单), 按组内 tags 顺序返回分页。
     * 用于幻灯片分类入口: 金调同款"组名→子歌单网格"行为。
     */
    fun tagGroupPlaylists(groupName: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val names = tagGroupPlaylistNames(groupName)
        if (names.isEmpty()) return mutableListOf()
        val placeholders = names.joinToString(",") { "?" }
        val all = rows(
            "SELECT id, name, song_count, image FROM playlists " +
                "WHERE deleted_at IS NULL AND type=3 AND name IN ($placeholders)",
            names.toTypedArray(),
        ) { cursor ->
            arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getString(3))
        }.sortedBy { playlist -> names.indexOfFirst { it == playlist[1] } }
        return all.drop(offset).take(limit).toMutableList()
    }

    fun tagGroupPlaylistCount(groupName: String?): Int = tagGroupPlaylistNames(groupName).size

    fun songsInPlaylist(playlistId: String, offset: Int, limit: Int): MutableList<Song> = songs(
        "$SONG_SELECT INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
            "WHERE ps.playlist_id=? AND s.deleted_at IS NULL " +
            "ORDER BY ps.sort_no ASC LIMIT ? OFFSET ?",
        arrayOf(playlistId, limit.toString(), offset.toString()),
    )

    fun searchSongsInPlaylist(
        playlistId: String,
        keyword: String?,
        offset: Int,
        limit: Int,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return songsInPlaylist(playlistId, offset, limit)
        val args = mutableListOf(playlistId)
        val condition = songKeywordCondition(query, args)
        args += limit.toString()
        args += offset.toString()
        return songs(
            "$SONG_SELECT INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
                "WHERE ps.playlist_id=? AND s.deleted_at IS NULL AND $condition " +
                "ORDER BY ps.sort_no ASC LIMIT ? OFFSET ?",
            args.toTypedArray(),
        )
    }

    fun countSearchSongsInPlaylist(playlistId: String, keyword: String?): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return playlistSongCount(playlistId)
        val args = mutableListOf(playlistId)
        val condition = songKeywordCondition(query, args)
        return count(
            "SELECT COUNT(*) FROM songs s INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
                "WHERE ps.playlist_id=? AND s.deleted_at IS NULL AND $condition",
            args.toTypedArray(),
        )
    }

    fun songById(songId: String?): Song? {
        if (songId == null) return null
        return songs(
            "$SONG_SELECT WHERE s.id=? AND s.deleted_at IS NULL LIMIT 1",
            arrayOf(songId),
        ).firstOrNull()
    }

    fun songsByFilenames(filenames: Collection<String>): MutableList<Song> {
        if (filenames.isEmpty()) return mutableListOf()
        val result = mutableListOf<Song>()
        filenames.distinct().chunked(400).forEach { chunk ->
            val placeholders = List(chunk.size) { "?" }.joinToString(",")
            result += songs(
                "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.filename IN ($placeholders)",
                chunk.toTypedArray(),
            )
        }
        return result
    }

    /** Songs imported or downloaded by earlier app versions keep their directory in songs.path. */
    fun localPathSongs(): MutableList<Song> = songs(
        "$SONG_SELECT WHERE s.deleted_at IS NULL " +
            "AND s.path IS NOT NULL AND TRIM(s.path) != ''",
    )

    private fun songs(sql: String, args: Array<String>? = null): MutableList<Song> = rows(sql, args, ::songFromCursor)

    private fun songFromCursor(cursor: Cursor): Song = Song().apply {
        dbId = cursor.getString(0)
        title = cursor.getString(1)
        pinyin = cursor.getString(2)
        pinyinFull = cursor.getString(3)
        language = cursor.getString(4)
        filename = cursor.getString(5)
        dbPath = cursor.getString(6)
        accomp = cursor.getString(7)?.trim()?.toIntOrNull() ?: 0
        hotScore = cursor.getInt(8)
        localHotScore = cursor.getInt(9)
        lyricPath = cursor.getString(10)
        originalPath = cursor.getString(11)
        // Column 12 mirrors the numeric accomp mode in this schema, not a file path.
        accompanyPath = ""
        pOrigin = cursor.getString(13)
        pAccomp = cursor.getString(14)
        singerNames = cursor.getString(15)
        oModeChannels = cursor.getString(16)
        remote = false
        id = dbId
        singer = singerNames ?: "未知歌手"
        category = language ?: "国语"
        playCount = if (localHotScore > 0) localHotScore else hotScore
        path = resolveSongFilePath(this)
    }

    private fun count(sql: String, args: Array<String>? = null): Int {
        val db = database?.takeIf { isAvailable() } ?: return 0
        return runCatching {
            db.rawQuery(sql, args).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        }.getOrDefault(0)
    }

    private fun stringRows(sql: String, args: Array<String>? = null): MutableList<String> =
        rows(sql, args) { it.getString(0) }.filterNotNull().filter(String::isNotEmpty).toMutableList()

    private fun <T> rows(sql: String, args: Array<String>? = null, mapper: (Cursor) -> T): MutableList<T> {
        val db = database?.takeIf { isAvailable() } ?: return mutableListOf()
        return runCatching {
            db.rawQuery(sql, args).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(mapper(cursor))
                }.toMutableList()
            }
        }.onFailure { Log.e(TAG, "曲库查询失败", it) }.getOrDefault(mutableListOf())
    }

    private fun appendSingerFilters(sql: StringBuilder, args: MutableList<String>, area: String?, type: String?) {
        if (!area.isNullOrEmpty() && area != "全部") {
            sql.append("AND area=? ")
            args += area
        }
        if (!type.isNullOrEmpty() && type != "全部") {
            sql.append("AND type=? ")
            args += type
        }
    }

    private fun songKeywordCondition(
        query: String,
        args: MutableList<String>,
        tableAlias: String = "s.",
    ): String = textKeywordCondition(
        query,
        tableAlias,
        listOf("name", "name_cap", "name_full", "name_trim"),
        args,
    )

    /**
     * 中文搜索条件（电视端 71 万行曲库的防卡死方案）：
     * 1) 前缀直接走 name_trim 索引（毫秒级，覆盖绝大多数点歌输入）；
     * 2) 子串只在最热 SEARCH_SUBSTRING_POOL 首范围内做 LIKE，避免整表随机读 + 全量排序
     *    占住唯一的 SQLite 连接导致手机端搜歌/联想全部超时。
     */
    private fun chineseSearchCondition(
        query: String,
        args: MutableList<String>,
        tableAlias: String = "s.",
    ): String {
        val trimmed = query.replace(Regex("[\\s\\p{P}，。！？、；：“”‘’（）()\\[\\]【】]+"), "")
        val prefixKey = if (trimmed.isNotEmpty()) trimmed else query
        val escaped = prefixKey.replace("[", "[[]").replace("*", "[*]").replace("?", "[?]")
        args += "$escaped*"
        args += "%$query%"
        args += "%$query%"
        return "(${tableAlias}name_trim GLOB ? OR (${tableAlias}rowid IN " +
            "(SELECT rowid FROM songs ORDER BY rec_score DESC, local_hot_score DESC, hot_score DESC LIMIT $SEARCH_SUBSTRING_POOL) " +
            "AND (${tableAlias}name LIKE ? OR ${tableAlias}name_trim LIKE ?)))"
    }

    private fun findSingerIds(keyword: String, max: Int = 30): List<String> {
        val pattern = "%$keyword%"
        val args = arrayOf(pattern, pattern, pattern, pattern, max.toString())
        return rows(
            "SELECT id FROM singers WHERE deleted_at IS NULL AND " +
                "(name LIKE ? OR name_cap LIKE ? OR name_full LIKE ? OR name_trim LIKE ?) LIMIT ?",
            args,
        ) { it.getString(0) }.filterNotNull().filter { it.isNotEmpty() }
    }

    private fun textKeywordCondition(
        query: String,
        tableAlias: String,
        columns: List<String>,
        args: MutableList<String>,
    ): String {
        val latinQuery = query.all { it.code < 128 }
        return if (latinQuery) {
            // 拼音/英文:仅用前缀 GLOB 命中索引列(name_cap 首字母 / name_full 全拼)。
            // 之前对 name/name_trim 也做 GLOB 会退化成 67 万行全表扫描,导致检索极慢。
            val pattern = query.uppercase(Locale.ROOT).replace("[", "[[]") + "*"
            val indexed = columns.filter { it == "name_cap" || it == "name_full" }.ifEmpty { columns }
            repeat(indexed.size) { args += pattern }
            indexed.joinToString(prefix = "(", postfix = ")", separator = " OR ") {
                "$tableAlias$it GLOB ?"
            }
        } else {
            // 中文:LIKE '%..%' 本就走全表扫描,这里只在中文列(name_trim / name)上匹配,
            // 去掉拼音列可显著减少每行的比较次数。
            val pattern = "%$query%"
            val textColumns = columns.filter { it == "name_trim" || it == "name" }.ifEmpty { columns }
            repeat(textColumns.size) { args += pattern }
            textColumns.joinToString(prefix = "(", postfix = ")", separator = " OR ") {
                "$tableAlias$it LIKE ?"
            }
        }
    }

    private fun readCdnPath(): String {
        val db = database ?: return DEFAULT_CDN_PATH
        return runCatching {
            db.rawQuery(
                "SELECT cdn_path FROM global_confs WHERE cdn_path IS NOT NULL AND TRIM(cdn_path) != '' LIMIT 1",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else DEFAULT_CDN_PATH
            }
        }.getOrDefault(DEFAULT_CDN_PATH).trimEnd('/') + "/"
    }

    private fun resolveSingerImageUrl(image: String?): String? {
        val value = image?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.startsWith("/")) return value
        val url = if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            cdnPath + Uri.encode(value, "/")
        }
        return if ('?' in url) url else "$url?imageView2/1/w/100/h/100/q/95!/format/webp"
    }

    companion object {
        private const val TAG = "MuseDatabase"
        private const val DEFAULT_CDN_PATH = "https://pub.mcdn.cherryonline.cn/"
        const val PAGE_SIZE = 10
        /** 搜索结果条数统计上限:达到该值即视为“足够多”,终止 COUNT 扫描以加速检索。 */
        const val SEARCH_COUNT_CAP = 2000
        /** 中文子串搜索只扫描最热的前 N 首（按推荐分索引顺序），避免电视端全表扫描卡死。 */
        private const val SEARCH_SUBSTRING_POOL = 30000
        /**
         * 视频根目录。**必须是运行时取值**：存储根由 [AppPaths.init] 在启动时解析，
         * 不能再像以前那样用 `const val` 把 `/storage/emulated/0/...` 编译期内联进去。
         */
        val VIDEO_ROOT: String get() = AppPaths.videoDir.absolutePath
        const val CLOUD_SONG_DIR = "cloud-song"
        const val LOCAL_SONG_DIR = "local"

        private const val SONG_SELECT =
            "SELECT s.id, s.name, s.name_cap, s.name_full, s.lang, s.filename, " +
                "s.path, s.accomp, s.hot_score, s.local_hot_score, s.lyrics, " +
                "s.original, s.accomp as accomp_path, '' as p_origin, '' as p_accomp, " +
                "(SELECT group_concat(sg.name,'、') FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON sg.id=ssr.singer_id WHERE ssr.song_id=s.id) AS singer_names, " +
                "s.o_mode_channels_str FROM songs s "
        // Matches the source database's rec/local-hot/hot composite indexes. DESC already puts NULL last.
        private const val RECOMMEND_ORDER =
            "ORDER BY s.rec_score DESC, s.local_hot_score DESC, s.hot_score DESC"

        @JvmStatic
        fun resolveSongFilePath(song: Song?): String {
            if (song == null) return ""
            song.dbPath?.takeIf(String::isNotEmpty)?.let { path ->
                val relative = path.trimStart('/')
                return File(File(AppPaths.root, relative), song.filename.orEmpty()).absolutePath
            }
            return song.filename?.takeIf(String::isNotEmpty)?.let { filename ->
                File(AppPaths.cloudSongsDir, filename).absolutePath
            }.orEmpty()
        }

        @JvmStatic
        fun getStandardLocalPath(filename: String?): String =
            filename?.takeIf(String::isNotEmpty)?.let { "$VIDEO_ROOT/$CLOUD_SONG_DIR/$it" }.orEmpty()

        @JvmStatic
        fun songDirectories(): List<File> = listOf(AppPaths.cloudSongsDir)

        @JvmStatic
        fun defaultDbFile(): File = AppPaths.databaseFile

        private fun findDatabaseFile(): File? {
            return AppPaths.databaseFile.takeIf { it.exists() && it.canRead() }
        }

        private fun pageArgs(limit: Int, offset: Int) = arrayOf(limit.toString(), offset.toString())
    }
}
