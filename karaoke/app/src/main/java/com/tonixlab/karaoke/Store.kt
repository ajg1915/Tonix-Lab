package com.tonixlab.karaoke

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

/** Your song library and your recordings, kept on the phone. */
class Store(private val ctx: Context) {

    class Song(val id: String, val uri: Uri, var name: String, var lyrics: String)

    class Recording(
        val id: String,
        val mix: File,
        val vocal: File,
        val song: String,
        val effect: String,
        val mediaUri: Uri?,
        val seconds: Int,
        val video: File? = null,
        val videoUri: Uri? = null
    ) {
        val label: String
            get() = try {
                val d = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(id.removePrefix("rec_"))
                if (d != null) SimpleDateFormat("MMM d, h:mm a", Locale.US).format(d) else id
            } catch (e: Exception) {
                id
            }
    }

    val recDir: File
        get() = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Recordings").apply { mkdirs() }

    private val songsFile: File get() = File(ctx.filesDir, "songs.json")

    // ---------------------------------------------------------------- songs

    fun songs(): MutableList<Song> {
        val out = mutableListOf<Song>()
        try {
            val arr = JSONArray(songsFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Song(o.getString("id"), Uri.parse(o.getString("uri")), o.optString("name", "Song"), o.optString("lyrics", "")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun saveSongs(list: List<Song>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(JSONObject().put("id", s.id).put("uri", s.uri.toString()).put("name", s.name).put("lyrics", s.lyrics))
        }
        try {
            songsFile.writeText(arr.toString())
        } catch (e: Exception) {
        }
    }

    fun addSong(uri: Uri): Song {
        val list = songs()
        list.firstOrNull { it.uri == uri }?.let { return it }
        val name = TrackDecoder.displayName(ctx, uri).substringBeforeLast('.')
        val s = Song(UUID.randomUUID().toString(), uri, name, "")
        list.add(s)
        list.sortBy { it.name.lowercase() }
        saveSongs(list)
        return s
    }

    fun updateSong(s: Song) {
        val list = songs()
        val i = list.indexOfFirst { it.id == s.id }
        if (i >= 0) list[i] = s
        saveSongs(list)
    }

    fun removeSong(id: String) = saveSongs(songs().filter { it.id != id })

    // ---------------------------------------------------------------- recordings

    fun recordings(): List<Recording> {
        val out = mutableListOf<Recording>()
        val infos = recDir.listFiles { f -> f.name.startsWith("rec_") && f.name.endsWith(".json") } ?: return out
        for (f in infos) {
            try {
                val o = JSONObject(f.readText())
                val id = f.name.removeSuffix(".json")
                val mix = File(recDir, "${id}_mix.wav")
                if (!mix.exists()) continue
                out.add(
                    Recording(
                        id, mix, File(recDir, "${id}_vocal.wav"),
                        o.optString("song", "Recording"), o.optString("effect", ""),
                        o.optString("mediaUri", "").takeIf { it.isNotBlank() }?.let { Uri.parse(it) },
                        o.optInt("seconds", 0),
                        File(recDir, "${id}_video.mp4").takeIf { it.exists() },
                        o.optString("videoUri", "").takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                    )
                )
            } catch (e: Exception) {
            }
        }
        out.sortByDescending { it.id }
        return out
    }

    /** Saves a finished mix's details and puts a copy in Music › Karaoke so any app can open it. */
    fun saveRecording(id: String, mix: File, song: String, effect: String, seconds: Int, video: File? = null): Recording {
        val base = "${song.take(40)} - ${id.removePrefix("rec_")}".replace(Regex("[^A-Za-z0-9 ._()-]"), "_")
        val media = publish(mix, "$base.wav")
        val vMedia = video?.let { publishVideo(it, "$base.mp4") }
        val o = JSONObject().put("song", song).put("effect", effect).put("seconds", seconds)
        if (media != null) o.put("mediaUri", media.toString())
        if (vMedia != null) o.put("videoUri", vMedia.toString())
        File(recDir, "$id.json").writeText(o.toString())
        return Recording(id, mix, File(recDir, "${id}_vocal.wav"), song, effect, media, seconds, video, vMedia)
    }

    /** Leftover camera clips from a take that never finished (for example if the app was closed). */
    fun cleanCameraLeftovers() {
        recDir.listFiles { f -> f.name.startsWith("cam_") && f.name.endsWith(".mp4") }?.forEach { it.delete() }
    }

    fun deleteRecording(r: Recording) {
        listOfNotNull(r.mediaUri, r.videoUri).forEach {
            try {
                ctx.contentResolver.delete(it, null, null)
            } catch (e: Exception) {
            }
        }
        r.video?.delete()
        r.mix.delete()
        r.vocal.delete()
        File(recDir, "${r.id}.json").delete()
    }

    /**
     * Saves a copy of a recording in the phone's Downloads › Karaoke folder.
     * WAV is the full-quality file; M4A is about a tenth of the size and plays everywhere.
     * MP4 is the video with your sound, for takes filmed with the camera.
     * Returns the file name that was saved.
     */
    fun download(r: Recording, kind: String): String {
        val m4a = kind == "m4a"
        val mp4 = kind == "mp4"
        val base = "${r.song.take(40)} - ${r.label}".replace(Regex("[^A-Za-z0-9 ._()-]"), "_").trim()
        val name = base + when { m4a -> ".m4a"; mp4 -> ".mp4"; else -> ".wav" }
        var tmp: File? = null
        val src = when {
            m4a -> File(ctx.cacheDir, "${r.id}.m4a").also { tmp = it; Aac.encode(r.mix, it) }
            mp4 -> r.video ?: throw IllegalStateException("This take has no video")
            else -> r.mix
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, when { m4a -> "audio/mp4"; mp4 -> "video/mp4"; else -> "audio/wav" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Karaoke")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val col = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = ctx.contentResolver.insert(col, values) ?: throw IllegalStateException("Downloads is not available")
            ctx.contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("Could not write to Downloads")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return name
        } finally {
            tmp?.delete()
        }
    }

    /**
     * Finds recordings in Music › Karaoke (for example from before a reinstall) that are
     * missing from the list, and brings them back. Returns how many were restored.
     */
    fun restoreFromMusic(): Int {
        val have = recordings().map { it.id }.toMutableSet()
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(Environment.DIRECTORY_MUSIC + "/Karaoke%")
        val stampRe = Regex("(\\d{8}_\\d{6})")
        var count = 0
        ctx.contentResolver.query(col, proj, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                val idCol = c.getLong(0)
                val display = c.getString(1) ?: continue
                if (!display.endsWith(".wav", true)) continue
                val stamp = stampRe.findAll(display).lastOrNull()?.value ?: continue
                val id = "rec_$stamp"
                if (id in have) continue
                val song = display.substringBeforeLast(" - ", "Recording").replace('_', ' ').trim().ifBlank { "Recording" }
                val uri = android.content.ContentUris.withAppendedId(col, idCol)
                val mix = File(recDir, "${id}_mix.wav")
                try {
                    ctx.contentResolver.openInputStream(uri)?.use { inp -> mix.outputStream().use { inp.copyTo(it) } } ?: continue
                    val seconds = wavSeconds(mix)
                    val o = JSONObject().put("song", song).put("effect", "").put("seconds", seconds).put("mediaUri", uri.toString())
                    File(recDir, "$id.json").writeText(o.toString())
                    have.add(id)
                    count++
                } catch (e: Exception) {
                    mix.delete()
                }
            }
        }
        return count
    }

    private fun wavSeconds(f: File): Int = try {
        java.io.RandomAccessFile(f, "r").use { r ->
            val h = ByteArray(44)
            r.readFully(h)
            val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val byteRate = b.getInt(28)
            if (byteRate > 0) ((f.length() - 44) / byteRate).toInt() else 0
        }
    } catch (e: Exception) {
        0
    }

    /** Puts a copy of a karaoke video in Movies › Karaoke so it shows in the gallery. */
    private fun publishVideo(f: File, name: String): Uri? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Karaoke")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = ctx.contentResolver.insert(col, values)
        if (uri != null) {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
        }
        uri
    } catch (e: Exception) {
        null
    }

    private fun publish(f: File, name: String): Uri? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Karaoke")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = ctx.contentResolver.insert(col, values)
        if (uri != null) {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
        }
        uri
    } catch (e: Exception) {
        null
    }
}

/** Lyrics: LRC files ("[01:23.45] line") scroll in time; plain text scrolls with the song. */
class Lyrics(text: String) {
    class Line(val ms: Long, val text: String)

    val lines: List<Line>
    val timed: Boolean

    init {
        val tag = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
        val timedLines = mutableListOf<Line>()
        val plain = mutableListOf<Line>()
        for (raw in text.replace("\r", "").split('\n')) {
            val tags = tag.findAll(raw).toList()
            val body = raw.replace(tag, "").trim()
            if (tags.isNotEmpty()) {
                for (t in tags) {
                    val m = t.groupValues[1].toLong()
                    val s = t.groupValues[2].toLong()
                    val f = t.groupValues[3]
                    val frac = if (f.isEmpty()) 0L else (f.padEnd(3, '0').take(3)).toLong()
                    timedLines.add(Line(m * 60000 + s * 1000 + frac, body))
                }
            } else if (!Regex("^\\[[a-zA-Z]+:.*]$").matches(raw.trim())) {
                plain.add(Line(-1, raw.trim()))
            }
        }
        timed = timedLines.isNotEmpty()
        lines = if (timed) timedLines.sortedBy { it.ms } else plain.dropWhile { it.text.isEmpty() }.dropLastWhile { it.text.isEmpty() }
    }

    /** Index of the line to highlight at this point of the song. */
    fun current(posMs: Long, durMs: Long): Int {
        if (lines.isEmpty()) return -1
        if (timed) {
            var idx = -1
            for (i in lines.indices) if (lines[i].ms <= posMs) idx = i else break
            return idx
        }
        if (durMs <= 0) return 0
        return ((posMs.toDouble() / durMs) * lines.size).toInt().coerceIn(0, lines.size - 1)
    }
}
