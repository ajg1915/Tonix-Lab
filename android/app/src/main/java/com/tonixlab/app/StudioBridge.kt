package com.tonixlab.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Links the Studio web page (inside the app's WebView) with the phone:
 *  - window.TonixApp.takes() lists the takes recorded in the Record tab
 *  - __app/take/<file> and __app/track/<takeId> serve their audio, same-origin
 *  - saveBegin / saveChunk / saveEnd write the Studio's saved takes to Music › TonixLab
 */
class StudioBridge(private val ctx: Context) {

    val takesDir: File
        get() = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Tonix").apply { mkdirs() }

    /** Writes the note that ties a take to the backing track it was sung over. */
    fun writeTakeInfo(vocal: File, trackUri: Uri?, trackName: String?) {
        val id = vocal.name.removeSuffix("_vocal.wav")
        val j = JSONObject()
        j.put("id", id)
        if (trackUri != null) j.put("trackUri", trackUri.toString())
        if (trackName != null) j.put("trackName", trackName)
        try {
            File(takesDir, "$id.json").writeText(j.toString())
        } catch (e: Exception) {
        }
    }

    private fun info(id: String): JSONObject? = try {
        JSONObject(File(takesDir, "$id.json").readText())
    } catch (e: Exception) {
        null
    }

    private fun label(id: String): String {
        val stamp = id.removePrefix("take_")
        return try {
            val d = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(stamp)
            if (d != null) SimpleDateFormat("MMM d, h:mm a", Locale.US).format(d) else id
        } catch (e: Exception) {
            id
        }
    }

    @JavascriptInterface
    fun takes(): String {
        val arr = JSONArray()
        val vocals = takesDir.listFiles { f -> f.name.startsWith("take_") && f.name.endsWith("_vocal.wav") }
            ?.sortedByDescending { it.name } ?: emptyList()
        for (v in vocals) {
            val id = v.name.removeSuffix("_vocal.wav")
            val inf = info(id)
            val o = JSONObject()
            o.put("id", id)
            o.put("label", label(id))
            o.put("vocal", v.name)
            val mix = File(takesDir, "${id}_mix.wav")
            if (mix.exists()) o.put("mix", mix.name)
            val hasTrack = inf?.has("trackUri") == true
            o.put("track", hasTrack)
            if (hasTrack) o.put("trackName", inf?.optString("trackName", "Track"))
            arr.put(o)
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun isApp(): Boolean = true

    // ---------------------------------------------------------------- saving

    private class Save(val name: String, val out: OutputStream, val uri: Uri?, val file: File?, val where: String)
    private val saves = HashMap<String, Save>()
    private var nextTok = 1

    @JavascriptInterface
    fun saveBegin(name: String, mime: String): String {
        val safe = name.replace(Regex("[^A-Za-z0-9 ._()-]"), "_").ifBlank { "tonix_take" }
        val video = mime.startsWith("video/")
        val folder = (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC) + "/TonixLab"
        return try {
            val s: Save = if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                    put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val col = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = ctx.contentResolver.insert(col, v) ?: return ""
                val os = ctx.contentResolver.openOutputStream(uri) ?: return ""
                Save(safe, os, uri, null, folder.replace("/", " › "))
            } else {
                val f = File(takesDir, safe)
                Save(safe, f.outputStream(), null, f, "the app's Tonix folder")
            }
            synchronized(saves) {
                val tok = "s${nextTok++}"
                saves[tok] = s
                tok
            }
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun saveChunk(tok: String, b64: String): Boolean {
        val s = synchronized(saves) { saves[tok] } ?: return false
        return try {
            s.out.write(Base64.decode(b64, Base64.DEFAULT))
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Returns where the file went (for the toast), or "" if it failed. */
    @JavascriptInterface
    fun saveEnd(tok: String): String {
        val s = synchronized(saves) { saves.remove(tok) } ?: return ""
        return try {
            s.out.close()
            if (s.uri != null && Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(s.uri, v, null, null)
            }
            s.where
        } catch (e: Exception) {
            ""
        }
    }

    // ---------------------------------------------------------------- serving audio to the page

    /** Answers __app/... requests from the Studio page; null for everything else. */
    fun intercept(url: String): WebResourceResponse? {
        val i = url.indexOf("/__app/")
        if (i < 0) return null
        val rest = Uri.decode(url.substring(i + 7).substringBefore('?'))
        return try {
            when {
                rest.startsWith("take/") -> {
                    val name = rest.removePrefix("take/")
                    if (name.contains('/') || name.contains("..") || !name.endsWith(".wav")) return notFound()
                    val f = File(takesDir, name)
                    if (!f.exists()) return notFound()
                    ok("audio/wav", FileInputStream(f))
                }
                rest.startsWith("track/") -> {
                    val id = rest.removePrefix("track/")
                    if (id.contains('/') || id.contains("..")) return notFound()
                    val u = info(id)?.optString("trackUri")?.takeIf { it.isNotBlank() } ?: return notFound()
                    val uri = Uri.parse(u)
                    val mime = ctx.contentResolver.getType(uri) ?: "audio/mpeg"
                    val stream = ctx.contentResolver.openInputStream(uri) ?: return notFound()
                    ok(mime, stream)
                }
                else -> notFound()
            }
        } catch (e: Exception) {
            notFound()
        }
    }

    private fun ok(mime: String, stream: java.io.InputStream): WebResourceResponse =
        WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), stream)

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
}
