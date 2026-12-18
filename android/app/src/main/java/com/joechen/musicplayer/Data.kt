package com.joechen.musicplayer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.MediaStore

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val folder: String,       // relative path, e.g. "Music/米津玄師/"
    val dateModified: Long,
    val size: Long
) {
    val uri: Uri get() = Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString())
}

class Db(context: Context) : SQLiteOpenHelper(context, "music.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE songs(
                id INTEGER PRIMARY KEY, title TEXT, artist TEXT, album TEXT,
                duration INTEGER, folder TEXT, modified INTEGER, size INTEGER)"""
        )
        db.execSQL("CREATE INDEX idx_songs_folder ON songs(folder)")
        db.execSQL(
            """CREATE TABLE lyrics(
                key TEXT PRIMARY KEY, synced TEXT, fetched INTEGER)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    fun loadSongs(): List<Song> {
        val out = ArrayList<Song>()
        readableDatabase.query(
            "songs", arrayOf("id", "title", "artist", "album", "duration", "folder", "modified", "size"),
            null, null, null, null, "folder, title"
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Song(
                        c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "",
                        c.getString(3) ?: "", c.getLong(4), c.getString(5) ?: "",
                        c.getLong(6), c.getLong(7)
                    )
                )
            }
        }
        return out
    }

    /** Diff-apply a fresh MediaStore scan: insert new, update changed, delete removed. */
    fun syncSongs(fresh: List<Song>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = HashMap<Long, Pair<Long, Long>>() // id -> (modified, size)
            db.query("songs", arrayOf("id", "modified", "size"), null, null, null, null, null).use { c ->
                while (c.moveToNext()) existing[c.getLong(0)] = c.getLong(1) to c.getLong(2)
            }
            val freshIds = HashSet<Long>(fresh.size)
            for (s in fresh) {
                freshIds.add(s.id)
                val old = existing[s.id]
                if (old == null || old.first != s.dateModified || old.second != s.size) {
                    val v = ContentValues().apply {
                        put("id", s.id); put("title", s.title); put("artist", s.artist)
                        put("album", s.album); put("duration", s.durationMs)
                        put("folder", s.folder); put("modified", s.dateModified); put("size", s.size)
                    }
                    db.insertWithOnConflict("songs", null, v, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            for (id in existing.keys) {
                if (id !in freshIds) db.delete("songs", "id=?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getLyrics(key: String): String? {
        readableDatabase.query("lyrics", arrayOf("synced"), "key=?", arrayOf(key), null, null, null).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    fun putLyrics(key: String, synced: String) {
        val v = ContentValues().apply {
            put("key", key); put("synced", synced); put("fetched", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("lyrics", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Lyrics cache has no expiry (v20 policy); cleared manually only. */
    fun clearLyrics() {
        writableDatabase.delete("lyrics", null, null)
    }

    fun lyricsCacheBytes(): Long {
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(LENGTH(synced)),0) FROM lyrics", null
        ).use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return 0
    }
}

object Scanner {
    /** One MediaStore pass; never opens individual files. */
    fun scan(context: Context): List<Song> {
        val out = ArrayList<Song>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.SIZE
        )
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val iMod = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            while (c.moveToNext()) {
                val name = c.getString(iName) ?: ""
                val lower = name.lowercase()
                if (!lower.endsWith(".mp3") && !lower.endsWith(".flac")) continue
                val title = c.getString(iTitle)?.takeIf { it.isNotBlank() }
                    ?: name.substringBeforeLast('.')
                out.add(
                    Song(
                        id = c.getLong(iId),
                        title = title,
                        artist = c.getString(iArtist) ?: "",
                        album = c.getString(iAlbum) ?: "",
                        durationMs = c.getLong(iDur),
                        folder = c.getString(iPath) ?: "",
                        dateModified = c.getLong(iMod),
                        size = c.getLong(iSize)
                    )
                )
            }
        }
        return out
    }
}
