package com.joechen.musicplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Album cover for the now-playing/settings page (v20, synced from PC v7).
 * Order: local cache -> embedded art (MediaMetadataRetriever /
 * MediaStore thumbnail) -> iTunes Search -> MusicBrainz + Cover Art
 * Archive. Only title/artist/album metadata is sent over the network.
 * Cover cache: no time expiry, ~500MB cap with LRU eviction.
 * Lyrics cache (Db) has no expiry either; both are cleared together
 * by the settings-page 「清除快取」 button.
 */
object Cover {
    private const val CAP_BYTES = 500L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 6 * 1024 * 1024

    private fun dir(context: Context): File =
        File(context.filesDir, "cover_cache").apply { mkdirs() }

    private fun key(song: Song): String {
        val raw = listOf(
            Lyrics.cleanTitle(song.title).lowercase(),
            Lyrics.displayArtist(song).lowercase(),
            song.album.trim().lowercase()
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Blocking; call on a background thread. Null = no cover found. */
    fun load(context: Context, song: Song): Bitmap? {
        val d = dir(context)
        val imgFile = File(d, key(song) + ".img")
        val missFile = File(d, key(song) + ".miss")
        if (imgFile.exists()) {
            imgFile.setLastModified(System.currentTimeMillis()) // LRU touch
            BitmapFactory.decodeFile(imgFile.path)?.let { return it }
            imgFile.delete() // corrupt cache entry
        }
        if (missFile.exists()) return null

        var networkError = false
        val bytes: ByteArray? =
            embedded(context, song)
                ?: try { itunes(song) } catch (e: Exception) { networkError = true; null }
                ?: try { musicBrainz(song) } catch (e: Exception) { networkError = true; null }

        if (bytes == null) {
            // Only remember a miss when the sources actually answered;
            // a network failure retries next time.
            if (!networkError) missFile.writeText("1")
            return null
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        try {
            imgFile.writeBytes(bytes)
            evict(d)
        } catch (_: Exception) { /* cache write is best-effort */ }
        return bmp
    }

    private fun embedded(context: Context, song: Song): ByteArray? {
        try {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, song.uri)
                mmr.embeddedPicture?.let { if (it.isNotEmpty()) return it }
            } finally {
                mmr.release()
            }
        } catch (_: Exception) { /* fall through to thumbnail */ }
        return try {
            val bmp = context.contentResolver.loadThumbnail(
                song.uri, Size(512, 512), null
            )
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null // no album art in MediaStore
        }
    }

    private fun itunes(song: Song): ByteArray? {
        val pair = Lyrics.namePairs(song).firstOrNull() ?: return null
        val term = listOf(pair.artist, pair.title)
            .filter { it.isNotBlank() }.joinToString(" ")
        if (term.isBlank()) return null
        val url = "https://itunes.apple.com/search?term=${enc(term)}" +
            "&media=music&entity=song&limit=10&country=JP"
        val json = JSONObject(httpGetText(url) ?: return null)
        val results = json.optJSONArray("results") ?: return null
        var bestArt: String? = null
        var bestScore = 0.0
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val art = r.optString("artworkUrl100")
            if (art.isBlank()) continue
            val titleSim = Lyrics.similarity(pair.title, r.optString("trackName"))
            val artistSim = if (pair.artist.isBlank()) 0.5
                else Lyrics.similarity(pair.artist, r.optString("artistName"))
            val score = titleSim * 0.7 + artistSim * 0.3
            if (score > bestScore) { bestScore = score; bestArt = art }
        }
        if (bestArt == null || bestScore < 0.45) return null
        // 100x100 -> 600x600 variant of the same artwork
        return httpGetImage(bestArt.replace("100x100", "600x600"))
            ?: httpGetImage(bestArt)
    }

    private fun musicBrainz(song: Song): ByteArray? {
        val pair = Lyrics.namePairs(song).firstOrNull() ?: return null
        if (pair.title.isBlank()) return null
        val q = if (pair.artist.isBlank())
            "recording:\"${pair.title}\""
        else
            "recording:\"${pair.title}\" AND artist:\"${pair.artist}\""
        val url = "https://musicbrainz.org/ws/2/recording/?query=${enc(q)}" +
            "&fmt=json&limit=5"
        val json = JSONObject(httpGetText(url) ?: return null)
        val recs = json.optJSONArray("recordings") ?: return null
        for (i in 0 until recs.length()) {
            val rec = recs.optJSONObject(i) ?: continue
            if (Lyrics.similarity(pair.title, rec.optString("title")) < 0.5) continue
            val releases = rec.optJSONArray("releases") ?: continue
            for (j in 0 until minOf(releases.length(), 3)) {
                val id = releases.optJSONObject(j)?.optString("id") ?: continue
                if (id.isBlank()) continue
                httpGetImage("https://coverartarchive.org/release/$id/front-500")
                    ?.let { return it }
            }
        }
        return null
    }

    private fun httpGetText(url: String): String? {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetImage(url: String): ByteArray? {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) return null
            val type = conn.contentType ?: ""
            if (!type.startsWith("image/")) return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            // must actually decode as an image
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            return if (opts.outWidth > 0 && opts.outHeight > 0) bytes else null
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MusicPlayer/2.9 (personal player)")
        }

    private fun evict(d: File) {
        val files = d.listFiles()?.filter { it.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= CAP_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= CAP_BYTES) break
            total -= f.length()
            f.delete()
        }
    }

    fun cacheBytes(context: Context): Long =
        dir(context).listFiles()?.sumOf { it.length() } ?: 0L

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
