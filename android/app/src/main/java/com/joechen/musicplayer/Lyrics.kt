package com.joechen.musicplayer

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

data class LyricLine(val timeMs: Long, val text: String)

object Lyrics {
    // v4: sequential fallback sources (LRCLIB -> Kugou -> Netease ->
    // PetitLyrics) + filename artist/title candidates; bump so old
    // cached misses retry with the new sources.
    fun key(song: Song): String =
        "v4|${cleanTitle(song.title).lowercase()}|${song.artist.lowercase()}|${song.durationMs / 1000}"

    /**
     * Language score for synced lyrics text. The user's library is
     * Japanese songs, and LRCLIB often has both a Japanese-script and a
     * romaji version; prefer kana/kanji over latin-only romaji.
     * kana counts most (unambiguous Japanese), kanji next, latin penalizes.
     */
    data class LangScore(val kana: Int, val kanji: Int, val latin: Int) {
        val hasKana: Boolean get() = kana > 0
        /** Kana present, or kanji-dominant text (not latin-only romaji). */
        val isJapaneseScript: Boolean get() = kana > 0 || kanji > latin
        /** Seconds of duration-difference this candidate may overcome. */
        val bonusSec: Double
            get() = when {
                kana > 0 -> 45.0 + minOf(kana, 200) * 0.05
                kanji > latin -> 20.0
                else -> 0.0
            }
    }

    fun langScore(lrc: String): LangScore {
        var kana = 0; var kanji = 0; var latin = 0
        for (ch in lrc) {
            when (ch.code) {
                in 0x3040..0x30FF, in 0xFF66..0xFF9D -> kana++   // hiragana/katakana
                in 0x4E00..0x9FFF -> kanji++
                in 0x41..0x5A, in 0x61..0x7A -> latin++
            }
        }
        return LangScore(kana, kanji, latin)
    }

    /**
     * Strip anime-song prefixes from a title for search purposes only
     * (display title stays untouched). Handles e.g.
     * "OP1-歌名", "ED1-歌名", "IN-歌名", "CH-歌名", "MOP-歌名",
     * "S1OP2-歌名", "S2ED1_歌名", "OP1：歌名", "OP1 歌名".
     * A bare space separator is only accepted when a season/number is
     * present, so real titles like "IN THE END" are not mangled.
     */
    fun cleanTitle(title: String): String {
        var t = title.trim()
        while (true) {
            val m = PREFIX_REGEX.find(t) ?: break
            val rest = t.substring(m.range.last + 1).trim()
            if (rest.isEmpty()) break
            t = rest
        }
        return t
    }

    private val PREFIX_REGEX = Regex(
        """^\s*(?:S\d+\s*)?(?:MOP|OP|ED|IN|CH)\d*\s*[-_：:－]\s*""" +
            """|^\s*(?:S\d+\s*)?(?:MOP|OP|ED|IN|CH)\d+\s+""" +
            """|^\s*S\d+\s*(?:MOP|OP|ED|IN|CH)\s+""",
        RegexOption.IGNORE_CASE
    )

    private fun usableArtist(song: Song): String =
        song.artist.trim().takeIf { it.isNotEmpty() && it != "<unknown>" } ?: ""

    /**
     * Candidate search titles, in order, deduped:
     * 1. known-prefix stripped (OP1-, S1OP2-, ...)
     * 2. part after the first "-" (prefix formats vary, but there is
     *    always a hyphen between prefix and title)
     * 3. original title
     */
    fun titleCandidates(title: String): List<String> {
        val original = title.trim()
        val afterHyphen = original.substringAfter('-', "").trim()
        return listOf(cleanTitle(original), afterHyphen, original)
            .filter { it.isNotEmpty() }
            .distinct()
    }

    data class NamePair(val title: String, val artist: String)

    /**
     * (title, artist) candidates for lyric search. Tag artist first;
     * then filename parsing for files whose name carries both artist
     * and title in unknown order/format, e.g.
     * "OP1-歌手 - 歌名", "歌名／歌手", "【歌手】歌名", "歌手「歌名」",
     * "歌名（歌手）", "歌名 by 歌手". Separator splits are tried in
     * both orders; a hit is validated by the source's returned
     * title/artist and duration, so the wrong order rarely sticks.
     */
    fun namePairs(song: Song): List<NamePair> {
        val pairs = ArrayList<NamePair>()
        fun add(title: String, artist: String) {
            val t = title.trim().trim('-', ' ', '　')
            val a = artist.trim().trim('-', ' ', '　')
            if (t.isEmpty() || t.length > 120) return
            val pair = NamePair(t, a)
            if (pair !in pairs) pairs.add(pair)
        }
        val tagArtist = usableArtist(song)
        val titles = titleCandidates(song.title)
        for (t in titles) add(t, tagArtist)

        // Filename-derived pairs from the prefix-stripped title.
        val base = titles.firstOrNull() ?: song.title.trim()
        val bracketPatterns = listOf(
            Regex("""^【(.+?)】\s*(.+)$"""),          // 【artist】title
            Regex("""^\[(.+?)]\s*(.+)$"""),            // [artist] title
            Regex("""^(.+?)「(.+?)」$"""),              // artist「title」
            Regex("""^(.+?)『(.+?)』$"""),
            Regex("""^(.+?)[（(](.+?)[）)]$"""),       // title（artist)
            Regex("""^(.+?)【(.+?)】$""")               // title【artist】
        )
        for ((i, re) in bracketPatterns.withIndex()) {
            val m = re.find(base) ?: continue
            val (x, y) = m.groupValues[1].trim() to m.groupValues[2].trim()
            if (i <= 3) { add(y, x); add(x, y) } else { add(x, y); add(y, x) }
        }
        Regex("""^(.+?)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE).find(base)?.let {
            add(it.groupValues[1], it.groupValues[2])
            add(it.groupValues[2], it.groupValues[1])
        }
        val separators = listOf(" - ", " – ", " — ", "／", "/", "・", "｜", "|", "：", " : ")
        for (sep in separators) {
            val idx = base.indexOf(sep)
            if (idx <= 0) continue
            val left = base.substring(0, idx).trim()
            val right = base.substring(idx + sep.length).trim()
            if (left.isEmpty() || right.isEmpty()) continue
            // "artist - title" is the most common order; try it first,
            // then the reverse. Skip splits that just repeat the tag.
            add(right, left)
            add(left, right)
            break
        }
        return pairs.take(if (tagArtist.isNotEmpty()) 5 else 8)
    }

    /** Artist for display when the tag is missing: bracket/by patterns
     *  are unambiguous; a separator split guesses "artist - title". */
    fun displayArtist(song: Song): String {
        val tag = usableArtist(song)
        if (tag.isNotEmpty()) return tag
        val base = titleCandidates(song.title).firstOrNull() ?: return ""
        Regex("""^【(.+?)】""").find(base)?.let { return it.groupValues[1].trim() }
        Regex("""^(.+?)「.+?」$""").find(base)?.let { return it.groupValues[1].trim() }
        Regex("""\s+by\s+(.+)$""", RegexOption.IGNORE_CASE).find(base)
            ?.let { return it.groupValues[1].trim() }
        Regex("""[（(](.+?)[）)]$""").find(base)?.let { return it.groupValues[1].trim() }
        for (sep in listOf(" - ", " – ", " — ", "／", "/")) {
            val idx = base.indexOf(sep)
            if (idx > 0) return base.substring(0, idx).trim()
        }
        return ""
    }

    private fun normalize(s: String): String =
        s.lowercase().filter { it.isLetterOrDigit() }

    /** Rough similarity 0..1 for validating a source's returned names. */
    fun similarity(a: String, b: String): Double {
        val x = normalize(a); val y = normalize(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        if (x.contains(y) || y.contains(x)) {
            return minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
        }
        // Longest common subsequence ratio.
        val dp = IntArray(y.length + 1)
        for (i in 1..x.length) {
            var prev = 0
            for (j in 1..y.length) {
                val tmp = dp[j]
                dp[j] = if (x[i - 1] == y[j - 1]) prev + 1 else maxOf(dp[j], dp[j - 1])
                prev = tmp
            }
        }
        return dp[y.length].toDouble() / maxOf(x.length, y.length)
    }

    private fun durationOk(candidateSec: Double, song: Song): Boolean {
        val target = song.durationMs / 1000.0
        if (target <= 0 || candidateSec <= 0) return true
        // Wide tolerance: wrong duration metadata in some files.
        return abs(candidateSec - target) <= maxOf(45.0, target * 0.4)
    }

    /**
     * Returns synced LRC text, "" if not found anywhere, null on
     * network error (so the miss is not cached).
     * Sources are queried SEQUENTIALLY, stopping at the first good
     * (Japanese-script) hit: LRCLIB -> Kugou -> Netease -> PetitLyrics.
     * A romaji-only hit is kept as fallback while later sources are
     * tried for a Japanese version. Blocking; call off-main.
     */
    fun fetch(song: Song): String? {
        val pairs = namePairs(song)
        var romajiFallback = ""
        var sawNetworkError = false

        fun consider(result: String?): String? {
            if (result == null) { sawNetworkError = true; return null }
            if (result.isEmpty()) return null
            if (langScore(result).isJapaneseScript) return result
            if (romajiFallback.isEmpty()) romajiFallback = result
            return null
        }

        val sources: List<(NamePair) -> String?> = listOf(
            { pair -> fetchLrclib(pair, song) },
            { pair -> fetchKugou(pair, song) },
            { pair -> fetchNetease(pair, song) },
            { pair -> fetchPetit(pair, song) }
        )
        for (source in sources) {
            for (pair in pairs) {
                val result = source(pair)
                consider(result)?.let { return it }
                // Network error: skip this source's remaining pairs
                // instead of timing out repeatedly; next source may work.
                if (result == null) break
            }
            if (romajiFallback.isNotEmpty() && source === sources.last()) break
        }
        if (romajiFallback.isNotEmpty()) return romajiFallback
        return if (sawNetworkError) null else ""
    }

    // ---------- LRCLIB ----------

    private fun fetchLrclib(pair: NamePair, song: Song): String? {
        var romaji = ""
        fun consider(r: String): String? {
            if (r.isEmpty()) return null
            if (langScore(r).isJapaneseScript) return r
            if (romaji.isEmpty()) romaji = r
            return null
        }
        if (pair.artist.isNotEmpty()) {
            val exact = getExact(pair.title, pair.artist, song, withDuration = true)
                ?: return null
            consider(exact)?.let { return it }
            val noDur = getExact(pair.title, pair.artist, song, withDuration = false)
                ?: return null
            consider(noDur)?.let { return it }
        }
        val searched = searchFuzzy(pair.title, pair.artist, song) ?: return null
        consider(searched)?.let { return it }
        return romaji.ifEmpty { searched }
    }

    /** /api/get exact match. Returns synced lyrics, "" on 404/empty, null on network error. */
    private fun getExact(
        title: String, artist: String, song: Song, withDuration: Boolean
    ): String? {
        val album = song.album.trim().takeIf { it.isNotEmpty() && it != "<unknown>" } ?: ""
        var q = "track_name=${enc(title)}&artist_name=${enc(artist)}&album_name=${enc(album)}"
        if (withDuration) q += "&duration=${song.durationMs / 1000}"
        val body = httpGet("https://lrclib.net/api/get?$q") ?: return null
        if (body.isEmpty()) return ""
        return try {
            JSONObject(body).optString("syncedLyrics", "")
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * /api/search fallback. Ranking combines duration closeness with
     * language preference; returned title/artist must resemble the
     * query so filename-order guesses cannot stick to a wrong song.
     */
    private fun searchFuzzy(title: String, artist: String, song: Song): String? {
        var q = "track_name=${enc(title)}"
        if (artist.isNotEmpty()) q += "&artist_name=${enc(artist)}"
        val body = httpGet("https://lrclib.net/api/search?$q") ?: return null
        if (body.isEmpty()) return ""
        return try {
            val arr = JSONArray(body)
            val targetSec = song.durationMs / 1000.0
            var best: String = ""
            var bestScore = Double.MAX_VALUE
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val synced = obj.optString("syncedLyrics", "")
                if (synced.isEmpty()) continue
                if (similarity(obj.optString("trackName"), title) < 0.5) continue
                if (artist.isNotEmpty() &&
                    similarity(obj.optString("artistName"), artist) < 0.4
                ) continue
                val dur = obj.optDouble("duration", -1.0)
                if (!durationOk(dur, song)) continue
                val diff = if (targetSec > 0 && dur > 0) abs(dur - targetSec) else 0.0
                val score = diff - langScore(synced).bonusSec
                if (score < bestScore) {
                    bestScore = score
                    best = synced
                }
            }
            best
        } catch (e: Exception) {
            ""
        }
    }

    // ---------- Kugou (酷狗) ----------

    private fun fetchKugou(pair: NamePair, song: Song): String? {
        val keyword = if (pair.artist.isNotEmpty()) "${pair.artist} - ${pair.title}"
            else pair.title
        var url = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc" +
            "&keyword=${enc(keyword)}"
        if (song.durationMs > 0) url += "&duration=${song.durationMs}"
        val body = httpGet(url) ?: return null
        if (body.isEmpty()) return ""
        val candidates = try {
            val arr = JSONObject(body).optJSONArray("candidates") ?: return ""
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (e: Exception) {
            return ""
        }
        val targetSec = song.durationMs / 1000.0
        val ranked = candidates.filter { c ->
            similarity(c.optString("song"), pair.title) >= 0.5 &&
                (pair.artist.isEmpty() ||
                    similarity(c.optString("singer"), pair.artist) >= 0.4 ||
                    similarity(c.optString("song"), pair.title) >= 0.9) &&
                durationOk(c.optDouble("duration", -1.0) / 1000.0, song)
        }.sortedBy { c ->
            val dur = c.optDouble("duration", -1.0) / 1000.0
            if (targetSec > 0 && dur > 0) abs(dur - targetSec) else 0.0
        }
        var romaji = ""
        for (c in ranked.take(3)) {
            val dl = httpGet(
                "https://lyrics.kugou.com/download?ver=1&client=pc" +
                    "&id=${enc(c.optString("id"))}" +
                    "&accesskey=${enc(c.optString("accesskey"))}" +
                    "&fmt=lrc&charset=utf8"
            ) ?: return null
            if (dl.isEmpty()) continue
            val lrc = try {
                val content = JSONObject(dl).optString("content", "")
                if (content.isEmpty()) ""
                else String(
                    android.util.Base64.decode(content, android.util.Base64.DEFAULT),
                    Charsets.UTF_8
                )
            } catch (e: Exception) {
                ""
            }
            if (lrc.isEmpty() || parse(lrc).isEmpty()) continue
            if (langScore(lrc).isJapaneseScript) return lrc
            if (romaji.isEmpty()) romaji = lrc
        }
        return romaji
    }

    // ---------- Netease （網易雲） ----------

    private fun fetchNetease(pair: NamePair, song: Song): String? {
        val keyword = if (pair.artist.isNotEmpty()) "${pair.title} ${pair.artist}"
            else pair.title
        val headers = mapOf("Referer" to "https://music.163.com/")
        val body = httpGet(
            "https://music.163.com/api/cloudsearch/pc?s=${enc(keyword)}" +
                "&type=1&offset=0&limit=8", headers
        ) ?: return null
        if (body.isEmpty()) return ""
        val songs = try {
            val arr = JSONObject(body).optJSONObject("result")
                ?.optJSONArray("songs") ?: return ""
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (e: Exception) {
            return ""
        }
        val targetSec = song.durationMs / 1000.0
        val ranked = songs.filter { s ->
            val singer = s.optJSONArray("ar")?.optJSONObject(0)
                ?.optString("name") ?: ""
            similarity(s.optString("name"), pair.title) >= 0.5 &&
                (pair.artist.isEmpty() || similarity(singer, pair.artist) >= 0.4 ||
                    similarity(s.optString("name"), pair.title) >= 0.9) &&
                durationOk(s.optLong("dt", -1) / 1000.0, song)
        }.sortedBy { s ->
            val dur = s.optLong("dt", -1) / 1000.0
            if (targetSec > 0 && dur > 0) abs(dur - targetSec) else 0.0
        }
        var romaji = ""
        for (s in ranked.take(3)) {
            val id = s.optLong("id", -1)
            if (id <= 0) continue
            val dl = httpGet(
                "https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1",
                headers
            ) ?: return null
            if (dl.isEmpty()) continue
            val lrc = try {
                JSONObject(dl).optJSONObject("lrc")?.optString("lyric", "") ?: ""
            } catch (e: Exception) {
                ""
            }
            if (lrc.isEmpty() || parse(lrc).isEmpty()) continue
            if (langScore(lrc).isJapaneseScript) return lrc
            if (romaji.isEmpty()) romaji = lrc
        }
        return romaji
    }

    // ---------- PetitLyrics （プチリリ, best-effort) ----------

    /**
     * Unofficial endpoint used by open-source clients. In live tests
     * (2026-12-18) it answered a status error for our requests, so
     * this is fail-safe: any error/empty parse is a miss and the
     * chain simply ends. If it answers, lyricsData is base64 LRC.
     */
    private fun fetchPetit(pair: NamePair, song: Song): String? {
        if (pair.artist.isEmpty()) return ""
        val q = "title=${enc(pair.title)}&artist=${enc(pair.artist)}" +
            "&album=${enc(song.album.trim())}" +
            "&duration=${song.durationMs / 1000}&lyricsType=3" +
            "&clientAppId=p1110417&terminalType=10"
        val body = httpGet("https://p1.petitlyrics.com/api/GetPetitLyricsData.php?$q")
            ?: return null
        if (body.isEmpty() || !body.contains("lyricsData")) return ""
        val m = Regex("""<lyricsData>([^<]+)</lyricsData>""").find(body)
            ?: return ""
        val lrc = try {
            String(
                android.util.Base64.decode(m.groupValues[1].trim(),
                    android.util.Base64.DEFAULT),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            return ""
        }
        return if (parse(lrc).isNotEmpty()) lrc else ""
    }

    /** Returns body on 200, "" on 404, null on other/network error. */
    private fun httpGet(
        url: String, headers: Map<String, String> = emptyMap()
    ): String? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "MusicPlayer/2.8 (personal use)")
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            when (conn.responseCode) {
                200 -> conn.inputStream.bufferedReader().readText()
                404 -> ""
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun parse(lrc: String): List<LyricLine> {
        val regex = Regex("""\[(\d+):(\d+)(?:[.:](\d+))?]""")
        val lines = ArrayList<LyricLine>()
        for (raw in lrc.lineSequence()) {
            val matches = regex.findAll(raw).toList()
            if (matches.isEmpty()) continue
            val text = raw.substring(matches.last().range.last + 1).trim()
            for (m in matches) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val frac = m.groupValues[3]
                val fracMs = when (frac.length) {
                    0 -> 0L
                    1 -> frac.toLong() * 100
                    2 -> frac.toLong() * 10
                    else -> frac.take(3).toLong()
                }
                lines.add(LyricLine(min * 60000 + sec * 1000 + fracMs, text))
            }
        }
        return lines.sortedBy { it.timeMs }
    }

    /** Index of the line active at posMs, or -1 before the first line. */
    fun currentIndex(lines: List<LyricLine>, posMs: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeMs <= posMs) {
                ans = mid; lo = mid + 1
            } else hi = mid - 1
        }
        return ans
    }

    fun currentLine(lines: List<LyricLine>, posMs: Long): String {
        val idx = currentIndex(lines, posMs)
        return if (idx >= 0) lines[idx].text else ""
    }
}
