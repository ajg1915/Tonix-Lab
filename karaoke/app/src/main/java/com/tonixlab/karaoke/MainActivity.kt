package com.tonixlab.karaoke

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import kotlin.concurrent.thread

class MainActivity : Activity(), Engine.Listener {
    // ---- colors ----
    private val ink = Color.parseColor("#0d0e11")
    private val panel = Color.parseColor("#1a1d23")
    private val panel2 = Color.parseColor("#22262e")
    private val line = Color.parseColor("#2b303a")
    private val lineHi = Color.parseColor("#3b4250")
    private val textColor = Color.parseColor("#ebe7de")
    private val mute = Color.parseColor("#9097a4")
    private val faint = Color.parseColor("#646a77")
    private val amber = Color.parseColor("#ffb340")
    private val amberSoft = Color.parseColor("#26ffb340")
    private val red = Color.parseColor("#ff4a3a")
    private val redSoft = Color.parseColor("#331a16")
    private val go = Color.parseColor("#3fcf8e")

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("karaoke", MODE_PRIVATE) }
    private lateinit var store: Store
    private lateinit var am: AudioManager

    // ---- screens ----
    private lateinit var songsView: View
    private lateinit var singView: View
    private lateinit var recsView: View
    private lateinit var tabSongs: Button
    private lateinit var tabSing: Button
    private lateinit var tabRecs: Button
    private var screen = 0

    // ---- songs screen ----
    private lateinit var songList: LinearLayout

    // ---- sing screen ----
    private lateinit var singTitle: TextView
    private lateinit var devLine: TextView
    private lateinit var devPanel: LinearLayout
    private lateinit var inSpin: Spinner
    private lateinit var outSpin: Spinner
    private lateinit var lyricScroll: ScrollView
    private lateinit var lyricBox: LinearLayout
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var playBtn: Button
    private lateinit var recBtn: Button
    private lateinit var fxSpin: Spinner
    private lateinit var settings: LinearLayout
    private lateinit var selfSwitch: Switch
    private lateinit var trackVolBar: SeekBar
    private lateinit var selfVolBar: SeekBar
    private lateinit var micBar: SeekBar
    private lateinit var micText: TextView
    private lateinit var alignBar: SeekBar
    private lateinit var alignText: TextView
    private lateinit var statusText: TextView
    private lateinit var camView: TextureView
    private lateinit var camBox: FrameLayout
    private lateinit var camBtn: Button
    private var cam: Cam? = null
    private var camOn = true
    private var starting = false
    private var asking = false
    private var lyricViews: List<TextView> = emptyList()
    private var lyrics: Lyrics? = null
    private var lastLyric = -2

    // ---- recordings screen ----
    private lateinit var recList: LinearLayout
    private var player: MediaPlayer? = null
    private var playingId: String? = null

    // ---- audio state ----
    private var inputs: List<AudioDeviceInfo> = emptyList()
    private var outputs: List<AudioDeviceInfo> = emptyList()
    private var engine: Engine? = null
    private var current: Store.Song? = null
    private var decoded: TrackDecoder.Song? = null
    private var decodedId: String? = null
    private var loading = false
    private var saving = false
    private var userSeeking = false

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            ui.postDelayed(this, 120)
        }
    }

    private val devCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = devicesChanged()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = devicesChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = panel
        store = Store(this)
        am = getSystemService(AUDIO_SERVICE) as AudioManager

        songsView = buildSongs()
        singView = buildSing()
        recsView = buildRecs()

        val content = FrameLayout(this).apply { setBackgroundColor(ink) }
        listOf(songsView, singView, recsView).forEach {
            content.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        tabSongs = btn("Songs") { show(0) }
        tabSing = btn("Sing") { show(1) }
        tabRecs = btn("Recordings") { show(2) }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(panel)
            setPadding(dp(8), dp(8), dp(8), dp(10))
            listOf(tabSongs, tabSing, tabRecs).forEach {
                addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(4); rightMargin = dp(4)
                })
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(tabs)
        })

        missingPerms().takeIf { it.isNotEmpty() }?.let { asking = true; requestPermissions(it, REQ_MIC) }
        thread(name = "karaoke-clean") { try { store.cleanCameraLeftovers() } catch (e: Exception) { } }
        refreshDevices()
        am.registerAudioDeviceCallback(devCallback, ui)
        renderSongs()
        val lastId = prefs.getString("song", null)
        current = store.songs().firstOrNull { it.id == lastId }
        show(if (store.songs().isEmpty()) 0 else 1)
        ui.post(ticker)
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        am.unregisterAudioDeviceCallback(devCallback)
        stopPlayer()
        cam?.shutdown()
        cam = null
        engine?.stop()
        engine = null
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        if (engine?.recording != true && !saving && !starting) cam?.close()
    }

    override fun onResume() {
        super.onResume()
        if (screen == 1) openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC || requestCode == REQ_CAM) {
            asking = false
            val ci = permissions.indexOf(Manifest.permission.CAMERA)
            if (ci >= 0 && grantResults.size == permissions.size && grantResults[ci] != PackageManager.PERMISSION_GRANTED) {
                setCam(false)
                toast("Camera is off. Tap Camera to turn it on and allow it.")
            }
            if (screen == 1) {
                if (requestCode == REQ_MIC && granted(Manifest.permission.RECORD_AUDIO)) ensureEngine()
                if (camOn && granted(Manifest.permission.CAMERA)) cam?.open()
            }
        }
        if (requestCode == REQ_RESTORE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) restoreRecs()
            else toast("Allow access to music files to bring back your recordings.")
        }
    }

    // ================================================================ navigation

    private fun show(i: Int) {
        if (engine?.recording == true || saving || starting) {
            toast("Finish the recording first.")
            return
        }
        screen = i
        songsView.visibility = if (i == 0) View.VISIBLE else View.GONE
        singView.visibility = if (i == 1) View.VISIBLE else View.GONE
        recsView.visibility = if (i == 2) View.VISIBLE else View.GONE
        styleBtn(tabSongs, i == 0)
        styleBtn(tabSing, i == 1)
        styleBtn(tabRecs, i == 2)
        if (i != 2) stopPlayer()
        if (i != 1) cam?.close()
        when (i) {
            0 -> { stopEngine(); renderSongs() }
            1 -> openSing()
            2 -> { stopEngine(); renderRecs() }
        }
    }

    // ================================================================ songs

    private fun buildSongs(): View {
        songList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = column(
            title("Songs"),
            sub("Add backing tracks from your phone. Tap Sing to start."),
            btn("+ Add songs") { pickSongs() }.also { styleBtn(it, true) },
            songList
        )
        return scroll(root)
    }

    private fun renderSongs() {
        songList.removeAllViews()
        val list = store.songs()
        if (list.isEmpty()) {
            songList.addView(sub("No songs yet. Tap Add songs and pick MP3, M4A or WAV tracks."), lp(12))
            return
        }
        for (s in list) {
            val name = TextView(this).apply {
                text = s.name
                textSize = 17f
                setTextColor(textColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val info = TextView(this).apply {
                text = if (s.lyrics.isBlank()) "No lyrics yet" else if (Lyrics(s.lyrics).timed) "Synced lyrics" else "Lyrics added"
                textSize = 12f
                setTextColor(faint)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(btn("Sing") { singSong(s) }.also { styleBtn(it, true) }, weighted())
                addView(btn("Lyrics") { editLyrics(s) }, weighted())
                addView(btn("Remove") { confirm("Remove ${s.name} from your songs?") { store.removeSong(s.id); if (current?.id == s.id) current = null; renderSongs() } }, weighted())
            }
            songList.addView(card(name, info, row), lp(12))
        }
    }

    private fun pickSongs() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SONGS)
    }

    private var lyricsFor: Store.Song? = null

    private fun editLyrics(s: Store.Song) {
        val edit = EditText(this).apply {
            setText(s.lyrics)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 8
            maxLines = 14
            gravity = Gravity.TOP
            hint = "Paste the lyrics here, one line per line.\nLRC lines like [00:12.50] scroll in time."
            setTextColor(textColor)
            setHintTextColor(faint)
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(edit) }
        AlertDialog.Builder(this)
            .setTitle("Lyrics: ${s.name}")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                s.lyrics = edit.text.toString()
                store.updateSong(s)
                if (current?.id == s.id) { current = s; loadLyrics() }
                renderSongs()
            }
            .setNeutralButton("Load file") { _, _ ->
                lyricsFor = s
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream"))
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_LYRICS)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_SONGS -> {
                val uris = mutableListOf<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                data.data?.let { if (uris.isEmpty()) uris.add(it) }
                for (u in uris) {
                    try {
                        contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (e: Exception) {
                    }
                    store.addSong(u)
                }
                renderSongs()
                toast(if (uris.size == 1) "Song added." else "${uris.size} songs added.")
            }
            REQ_LYRICS -> {
                val s = lyricsFor ?: return
                val u = data.data ?: return
                try {
                    val text = contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                    s.lyrics = text
                    store.updateSong(s)
                    if (current?.id == s.id) { current = s; loadLyrics() }
                    renderSongs()
                    editLyrics(s)
                } catch (e: Exception) {
                    toast("Could not read that lyrics file.")
                }
            }
        }
    }

    // ================================================================ sing

    private fun buildSing(): View {
        singTitle = TextView(this).apply {
            textSize = 22f
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
        }
        devLine = TextView(this).apply {
            textSize = 12f
            setTextColor(mute)
            typeface = Typeface.MONOSPACE
        }
        inSpin = Spinner(this).apply { background = round(panel2, lineHi, 8) }
        outSpin = Spinner(this).apply { background = round(panel2, lineHi, 8) }
        val pickListener = object : AdapterView.OnItemSelectedListener {
            var ready = false
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (ready && screen == 1 && engine?.recording != true) restartEngine()
                ready = true
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        inSpin.onItemSelectedListener = pickListener
        outSpin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var ready = false
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (ready && screen == 1 && engine?.recording != true) restartEngine()
                ready = true
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        devPanel = column(
            label("Mic (your USB or Type-C mic)"), inSpin,
            label("Earbuds (your wireless buds)"), outSpin,
            btn("Refresh devices") { refreshDevices(); restartEngine() }
        ).apply { visibility = View.GONE; setPadding(0, 0, 0, 0) }
        val devToggle = TextView(this).apply {
            text = "Change mic or buds ›"
            textSize = 13f
            setTextColor(amber)
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { devPanel.visibility = if (devPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }

        lyricBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(120), dp(4), dp(200))
        }
        lyricScroll = ScrollView(this).apply {
            background = round(panel, line, 12)
            isVerticalScrollBarEnabled = false
            addView(lyricBox)
        }

        camView = TextureView(this)
        camBox = FrameLayout(this).apply {
            background = round(Color.BLACK, lineHi, 10)
            clipToOutline = true
            addView(camView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        cam = Cam(this, camView) { msg -> ui.post { setStatus(msg, false) } }
        val lyricArea = FrameLayout(this).apply {
            addView(lyricScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(camBox, FrameLayout.LayoutParams(dp(108), dp(192), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(8); rightMargin = dp(8)
            })
        }
        camOn = prefs.getBoolean("camera", true)
        camBtn = btn("Camera") { toggleCam() }

        timeText = TextView(this).apply {
            textSize = 13f
            setTextColor(mute)
            typeface = Typeface.MONOSPACE
        }
        seek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    userSeeking = false
                    val d = decoded ?: return
                    engine?.seekFrame((sb.progress / 1000.0 * d.frames).toInt())
                }
            })
        }
        playBtn = btn("Play") { togglePlay() }
        recBtn = btn("● Record") { toggleRecord() }
        styleRec(false)

        fxSpin = Spinner(this).apply {
            background = round(panel2, lineHi, 8)
            adapter = adapter(Fx.PRESETS.map { "Voice: ${it.name}" })
            val saved = Fx.PRESETS.indexOfFirst { it.name == prefs.getString("fx", "Studio") }
            setSelection(if (saved >= 0) saved else 1)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val pr = Fx.PRESETS[pos]
                    engine?.fxPreset = pr
                    prefs.edit().putString("fx", pr.name).apply()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

        selfSwitch = Switch(this).apply {
            text = "Hear myself in the buds"
            textSize = 15f
            setTextColor(textColor)
            setOnCheckedChangeListener { _, on -> engine?.hearSelf = on }
        }
        trackVolBar = slider(100, prefs.getInt("trackVol", 80)) { v -> engine?.trackVol = v / 100f; prefs.edit().putInt("trackVol", v).apply() }
        selfVolBar = slider(100, prefs.getInt("selfVol", 80)) { v -> engine?.selfVol = v / 100f; prefs.edit().putInt("selfVol", v).apply() }
        micText = TextView(this).apply { textSize = 12f; setTextColor(mute) }
        micBar = slider(150, prefs.getInt("micVol", 100)) { v ->
            engine?.micGain = v / 100f
            prefs.edit().putInt("micVol", v).apply()
            showMic()
        }
        showMic()
        alignText = TextView(this).apply { textSize = 12f; setTextColor(mute) }
        alignBar = slider(500, prefs.getInt("alignMs", 0) + 100) { v ->
            engine?.alignMs = v - 100
            prefs.edit().putInt("alignMs", v - 100).apply()
            showAlign()
        }
        showAlign()
        settings = column(
            selfSwitch,
            label("Music volume"), trackVolBar,
            label("My voice in the buds"), selfVolBar,
            label("Align"), alignBar, alignText
        ).apply { visibility = View.GONE; setPadding(0, 0, 0, 0) }
        val setToggle = TextView(this).apply {
            text = "Settings ›"
            textSize = 13f
            setTextColor(amber)
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener { settings.visibility = if (settings.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }
        statusText = TextView(this).apply { textSize = 13f; setTextColor(mute) }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(playBtn, weighted())
            addView(camBtn, weighted())
            addView(recBtn, weighted(1.3f))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(singTitle)
            addView(devLine, lp(2))
            addView(devToggle)
            addView(devPanel, lp(4))
        }
        val bottomInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(seek)
            addView(timeText, lp(2))
            addView(buttons, lp(8))
            addView(fxSpin, lp(10))
            addView(label("My voice in the recording"), lp(10))
            addView(micBar)
            addView(micText)
            addView(statusText, lp(8))
            addView(setToggle, lp(4))
            addView(settings, lp(4))
        }
        val bottom = ScrollView(this).apply { addView(bottomInner) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(8))
            addView(top)
            addView(lyricArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
            addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        }.also { applyCamUi() }
    }

    // ================================================================ camera

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun missingPerms(): Array<String> = listOfNotNull(
        Manifest.permission.RECORD_AUDIO.takeIf { !granted(it) },
        Manifest.permission.CAMERA.takeIf { camOn && !granted(it) }
    ).toTypedArray()

    private fun applyCamUi() {
        camBox.visibility = if (camOn) View.VISIBLE else View.GONE
        lyricBox.setPadding(dp(4), dp(120), if (camOn) dp(120) else dp(4), dp(200))
        camBtn.text = if (camOn) "CAMERA ON" else "CAMERA OFF"
        styleBtn(camBtn, camOn)
    }

    private fun setCam(on: Boolean) {
        camOn = on
        prefs.edit().putBoolean("camera", on).apply()
        applyCamUi()
        if (on) openCamera() else cam?.close()
    }

    private fun toggleCam() {
        if (engine?.recording == true || saving || starting) return
        setCam(!camOn)
    }

    private fun openCamera() {
        if (!camOn || screen != 1) return
        if (!granted(Manifest.permission.CAMERA)) {
            if (!asking) {
                asking = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAM)
            }
            return
        }
        cam?.open()
    }

    private fun singSong(s: Store.Song) {
        current = s
        prefs.edit().putString("song", s.id).apply()
        show(1)
    }

    private fun openSing() {
        openCamera()
        val s = current
        if (s == null) {
            singTitle.text = "Pick a song"
            setStatus("Go to Songs and tap Sing on a track.", false)
            lyrics = null
            renderLyrics()
            updateButtons()
            return
        }
        singTitle.text = s.name
        loadLyrics()
        if (decodedId == s.id && decoded != null) {
            ensureEngine()
            return
        }
        stopEngine()
        decoded = null
        decodedId = null
        loading = true
        updateButtons()
        setStatus("Loading the song…", false)
        thread(name = "karaoke-decode") {
            try {
                val d = TrackDecoder.decode(this, s.uri)
                ui.post {
                    loading = false
                    if (current?.id != s.id) return@post
                    decoded = d
                    decodedId = s.id
                    if (screen == 1) ensureEngine()
                }
            } catch (e: Throwable) {
                ui.post {
                    loading = false
                    setStatus("Could not open this song. It may have been moved or deleted. Remove it and add it again.", false)
                    updateButtons()
                }
            }
        }
    }

    private fun loadLyrics() {
        lyrics = current?.lyrics?.takeIf { it.isNotBlank() }?.let { Lyrics(it) }
        renderLyrics()
    }

    private fun renderLyrics() {
        lyricBox.removeAllViews()
        lastLyric = -2
        val l = lyrics
        if (l == null || l.lines.isEmpty()) {
            lyricBox.addView(TextView(this).apply {
                text = if (current == null) "" else "No lyrics for this song.\nAdd them in Songs › Lyrics."
                textSize = 16f
                setTextColor(faint)
                gravity = Gravity.CENTER
            })
            lyricViews = emptyList()
            return
        }
        lyricViews = l.lines.map { ln ->
            TextView(this).apply {
                text = ln.text.ifEmpty { " " }
                textSize = 22f
                setTextColor(faint)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
            }
        }
        lyricViews.forEach { lyricBox.addView(it) }
    }

    private fun highlight(i: Int) {
        if (i == lastLyric) return
        lastLyric = i
        lyricViews.forEachIndexed { k, v ->
            v.setTextColor(if (k == i) amber else if (k < i) lineHi else mute)
            v.typeface = if (k == i) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            v.textSize = if (k == i) 26f else 22f
        }
        val v = lyricViews.getOrNull(i) ?: return
        v.post {
            val y = v.top - lyricScroll.height / 2 + v.height / 2
            lyricScroll.smoothScrollTo(0, y.coerceAtLeast(0))
        }
    }

    private fun tick() {
        if (screen != 1) return
        val d = decoded
        val e = engine
        if (d != null) {
            val pos = e?.songPos ?: 0
            val posMs = pos * 1000L / d.rate
            val durMs = d.frames * 1000L / d.rate
            timeText.text = "${fmt(posMs / 1000)} / ${fmt(durMs / 1000)}"
            if (!userSeeking) seek.progress = (pos.toDouble() / d.frames * 1000).toInt()
            lyrics?.let { if (e != null && (e.playing || e.recording || pos > 0)) highlight(it.current(posMs, durMs)) }
        } else {
            timeText.text = ""
        }
        if (e != null) {
            val want = if (e.playing && !e.recording) "Pause" else "Play"
            if (playBtn.text.toString() != want.uppercase()) playBtn.text = want.uppercase()
        }
    }

    private fun togglePlay() {
        val e = engine ?: return
        if (e.recording) return
        if (e.playing) e.pause() else e.play()
    }

    private fun toggleRecord() {
        val e = engine ?: return
        if (saving || starting) return
        if (e.recording) {
            finishTake()
            return
        }
        val c = cam
        if (camOn && c != null && c.ready) {
            starting = true
            recBtn.isEnabled = false
            playBtn.isEnabled = false
            camBtn.isEnabled = false
            seek.isEnabled = false
            setStatus("Starting the camera…", false)
            val f = java.io.File(store.recDir, "cam_${System.currentTimeMillis()}.mp4")
            c.startRecording(f) { ok -> ui.post { starting = false; recBtn.isEnabled = true; beginTake(ok) } }
        } else {
            beginTake(false)
        }
    }

    private fun beginTake(video: Boolean) {
        val e = engine
        if (e == null) {
            if (video) thread(name = "karaoke-cam-stop") { cam?.stopRecording()?.file?.delete() }
            camBtn.isEnabled = true
            updateButtons()
            return
        }
        e.startTake()
        styleRec(true)
        seek.isEnabled = false
        playBtn.isEnabled = false
        camBtn.isEnabled = false
        setStatus(if (video) "Recording you on camera. Sing it!" else "Recording. Sing it!", true)
        if (camOn && !video) toast("The camera wasn't ready, so this take is sound only.")
    }

    override fun onSongEnded() {
        ui.post { if (engine?.recording == true) finishTake() }
    }

    private fun finishTake() {
        val e = engine ?: return
        val s = current
        val d = decoded
        saving = true
        // Show the stop right away; the saving runs in the background with a progress number.
        styleRec(false)
        recBtn.isEnabled = false
        recBtn.text = "SAVING…"
        setStatus("Stopped. Saving your take…", false)
        var lastPct = -1
        val progress = { stage: String, f: Float ->
            val pct = (f * 100).toInt().coerceIn(0, 100)
            if (pct != lastPct) {
                lastPct = pct
                ui.post { if (saving) { recBtn.text = "SAVING $pct%"; setStatus("$stage… $pct%", false) } }
            }
        }
        val preset = Fx.PRESETS[fxSpin.selectedItemPosition.coerceIn(0, Fx.PRESETS.size - 1)]
        val tv = trackVolBar.progress / 100f
        val mv = micBar.progress / 100f
        thread(name = "karaoke-mix") {
            var saved: Store.Recording? = null
            var err: String? = null
            var videoErr: String? = null
            var clip: Cam.Clip? = null
            try {
                val take = e.stopTake()
                clip = try { cam?.stopRecording() } catch (ex: Exception) { null }
                if (take != null && take.frames > 0) {
                    val id = take.vocal.name.removeSuffix("_vocal.wav")
                    val mix = java.io.File(take.vocal.parentFile, "${id}_mix.wav")
                    val hasClip = clip != null
                    Mixer.render(take.vocal, take.frames, d, take.startSong, preset, tv, mv, e.rate, mix) { f ->
                        progress("Mixing your sound", if (hasClip) f * 0.5f else f)
                    }
                    var video: java.io.File? = null
                    val c = clip
                    if (c != null) {
                        val vf = java.io.File(take.vocal.parentFile, "${id}_video.mp4")
                        try {
                            Video.make(c.file, c.rotation, c.startNanos, mix, take.zeroNanos, vf, cacheDir) { f ->
                                progress("Putting your video together", 0.5f + f * 0.5f)
                            }
                            video = vf
                        } catch (ex: Exception) {
                            vf.delete()
                            videoErr = ex.message ?: "unknown error"
                        }
                    }
                    saved = store.saveRecording(id, mix, s?.name ?: "Recording", preset.name, (take.frames / e.rate).toInt(), video)
                }
            } catch (ex: Exception) {
                err = ex.message
            } finally {
                clip?.file?.delete()
            }
            ui.post {
                saving = false
                styleRec(false)
                seek.isEnabled = true
                camBtn.isEnabled = true
                updateButtons()
                when {
                    saved != null -> {
                        val hasVideo = saved!!.video != null
                        setStatus(
                            when {
                                hasVideo -> "Saved to Recordings, Movies › Karaoke and Music › Karaoke."
                                videoErr != null -> "Sound saved, but the video could not be made: $videoErr"
                                else -> "Saved to Recordings and Music › Karaoke."
                            }, videoErr == null
                        )
                        AlertDialog.Builder(this)
                            .setTitle("Recording saved")
                            .setMessage(if (hasVideo) "Watch it now?" else "Listen to it now?")
                            .setPositiveButton(if (hasVideo) "Watch" else "Listen") { _, _ ->
                                show(2)
                                if (hasVideo) watchRec(saved!!) else playRec(saved!!)
                            }
                            .setNegativeButton("Sing again", null)
                            .show()
                    }
                    err != null -> setStatus("Could not save: $err", false)
                    else -> setStatus("Nothing was recorded.", false)
                }
            }
        }
    }

    private fun showMic() {
        val v = micBar.progress
        micText.text = when {
            v == 100 -> "100% · normal"
            v < 100 -> "$v% · quieter than the music"
            else -> "$v% · louder"
        }
    }

    private fun showAlign() {
        val ms = alignBar.progress - 100
        alignText.text = when {
            ms == 0 -> "Auto. If your voice sounds late on recordings, slide right."
            ms > 0 -> "Auto + $ms ms earlier"
            else -> "Auto $ms ms (later)"
        }
    }

    // ================================================================ engine

    private fun ensureEngine() {
        if (engine != null || loading) { updateButtons(); return }
        val d = decoded ?: return
        if (current == null) return
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            if (!asking) { asking = true; requestPermissions(missingPerms(), REQ_MIC) }
            setStatus("Allow the microphone to sing.", false)
            return
        }
        val inDev = inputs.getOrNull(inSpin.selectedItemPosition)
        if (inDev == null) {
            setStatus("No mic found. Plug in your Type-C mic.", false)
            updateButtons()
            return
        }
        val outDev = outputs.getOrNull(outSpin.selectedItemPosition)
        try {
            val e = Engine(this, inDev, outDev, d, store.recDir, this)
            e.trackVol = trackVolBar.progress / 100f
            e.selfVol = selfVolBar.progress / 100f
            e.micGain = micBar.progress / 100f
            e.alignMs = alignBar.progress - 100
            e.fxPreset = Fx.PRESETS[fxSpin.selectedItemPosition.coerceIn(0, Fx.PRESETS.size - 1)]
            e.hearSelf = outDev != null && !Engine.isBt(outDev.type) && outDev.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            e.start()
            engine = e
            selfSwitch.isChecked = e.hearSelf
            devLine.text = "MIC  ${e.inName()}\nBUDS ${e.outName()}"
            val usb = inScore(inDev.type) >= 3
            val bt = outDev != null && Engine.isBt(outDev.type)
            setStatus(
                when {
                    !usb -> "Using the phone mic. Plug in your Type-C mic for better sound."
                    !bt -> "Ready. Connect your wireless buds to hear the music in them."
                    else -> "Ready. Tap Play to practice or Record to sing it."
                }, usb && bt
            )
        } catch (ex: Exception) {
            setStatus("Could not start audio: ${ex.message}", false)
        }
        updateButtons()
    }

    private fun stopEngine() {
        val e = engine ?: return
        engine = null
        thread(name = "karaoke-stop") { e.stop() }
        updateButtons()
    }

    private fun restartEngine() {
        if (engine?.recording == true) return
        stopEngine()
        if (screen == 1) ui.postDelayed({ ensureEngine() }, 150)
    }

    private fun updateButtons() {
        val e = engine
        playBtn.isEnabled = e != null && !e.recording && !saving
        recBtn.isEnabled = e != null && !saving
        seek.isEnabled = e != null && !e.recording
    }

    private fun devicesChanged() {
        if (engine?.recording == true) return
        refreshDevices()
        if (screen == 1) restartEngine()
    }

    private fun refreshDevices() {
        val prevIn = inputs.getOrNull(inSpin.selectedItemPosition)?.id
        val prevOut = outputs.getOrNull(outSpin.selectedItemPosition)?.id
        inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { isInput(it.type) }.sortedByDescending { inScore(it.type) }
        outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isOutput(it.type) }.sortedByDescending { outScore(it.type) }
        inSpin.adapter = adapter(inputs.map { devName(it) })
        outSpin.adapter = adapter(outputs.map { devName(it) })
        inputs.indexOfFirst { it.id == prevIn }.takeIf { it >= 0 }?.let { inSpin.setSelection(it, false) }
        outputs.indexOfFirst { it.id == prevOut }.takeIf { it >= 0 }?.let { outSpin.setSelection(it, false) }
    }

    private fun inScore(t: Int): Int = when (t) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 3
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> 2
        else -> 0
    }

    private fun outScore(t: Int): Int = when {
        Engine.isBt(t) -> 3
        t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
        t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 0
        else -> 1
    }

    private fun isInput(t: Int): Boolean = t == AudioDeviceInfo.TYPE_BUILTIN_MIC || inScore(t) > 0

    // Bluetooth call mode (SCO) is left out on purpose: it drops the buds to phone-call quality.
    private fun isOutput(t: Int): Boolean =
        Engine.isBt(t) ||
            t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            t == AudioDeviceInfo.TYPE_USB_DEVICE ||
            t == AudioDeviceInfo.TYPE_USB_HEADSET ||
            t == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            t == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            t == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            t == AudioDeviceInfo.TYPE_HDMI

    private fun devName(d: AudioDeviceInfo): String {
        val kind = when {
            inScore(d.type) == 3 -> "USB / Type-C"
            Engine.isBt(d.type) -> "Bluetooth"
            d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone mic"
            d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired"
            else -> "Other"
        }
        val name = d.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Device"
        return "$name ($kind)"
    }

    // ================================================================ recordings

    private fun buildRecs(): View {
        recList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val restore = btn("Bring back my recordings") { restoreRecs() }
        return scroll(column(title("Recordings"), sub("Your karaoke takes. Also saved in Music › Karaoke."), restore, recList))
    }

    private fun renderRecs() {
        recList.removeAllViews()
        val list = store.recordings()
        if (list.isEmpty()) {
            recList.addView(sub("No recordings yet. Pick a song and tap Record.\n\nReinstalled the app? Tap Bring back my recordings to restore your takes from Music › Karaoke."), lp(12))
            return
        }
        for (r in list) {
            val name = TextView(this).apply {
                text = r.song
                textSize = 17f
                setTextColor(textColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val info = TextView(this).apply {
                text = "${r.label} · ${fmt(r.seconds.toLong())}" + (if (r.effect.isNotBlank()) " · ${r.effect}" else "") + (if (r.video != null) " · Video" else "")
                textSize = 12f
                setTextColor(faint)
            }
            val playing = playingId == r.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                if (r.video != null) addView(btn("Watch") { watchRec(r) }.also { styleBtn(it, true) }, weighted())
                addView(btn(if (playing) "Stop" else "Play") { if (playingId == r.id) { stopPlayer(); renderRecs() } else playRec(r) }.also { styleBtn(it, playing) }, weighted())
                addView(btn("Download") { downloadRec(r) }.also { styleBtn(it, r.video == null) }, weighted())
            }
            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(btn("Share") { shareRec(r) }, weighted())
                addView(btn("Delete") { confirm("Delete this recording? This cannot be undone.") { if (playingId == r.id) stopPlayer(); store.deleteRecording(r); renderRecs() } }, weighted())
            }
            recList.addView(card(name, info, row, row2), lp(12))
        }
    }

    private fun playRec(r: Store.Recording) {
        stopPlayer()
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            mp.setDataSource(r.mix.absolutePath)
            outputs.getOrNull(outSpin.selectedItemPosition)?.let { mp.setPreferredDevice(it) }
            mp.setOnCompletionListener { stopPlayer(); renderRecs() }
            mp.prepare()
            mp.start()
            player = mp
            playingId = r.id
        } catch (e: Exception) {
            toast("Could not play that recording.")
        }
        renderRecs()
    }

    private fun watchRec(r: Store.Recording) {
        val f = r.video ?: return
        stopPlayer()
        renderRecs()
        val vv = VideoView(this)
        val box = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(vv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        }
        vv.setVideoPath(f.absolutePath)
        vv.setOnPreparedListener { it.start() }
        vv.setOnErrorListener { _, _, _ -> toast("Could not play that video."); true }
        vv.setOnClickListener { if (vv.isPlaying) vv.pause() else vv.start() }
        val holder = FrameLayout(this).apply {
            addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.7).toInt()))
        }
        AlertDialog.Builder(this)
            .setTitle(r.song)
            .setView(holder)
            .setPositiveButton("Close", null)
            .setOnDismissListener { vv.stopPlayback() }
            .show()
    }

    private fun stopPlayer() {
        player?.let {
            try { it.stop() } catch (e: Exception) { }
            it.release()
        }
        player = null
        playingId = null
    }

    private fun restoreRecs() {
        val perm = if (android.os.Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_AUDIO" else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(perm), REQ_RESTORE)
            return
        }
        toast("Looking in Music › Karaoke…")
        thread(name = "karaoke-restore") {
            val msg = try {
                when (val n = store.restoreFromMusic()) {
                    0 -> "Everything in Music › Karaoke is already in your list."
                    1 -> "Brought back 1 recording."
                    else -> "Brought back $n recordings."
                }
            } catch (e: Exception) {
                "Could not read Music › Karaoke: ${e.message ?: "unknown error"}"
            }
            ui.post {
                renderRecs()
                AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun downloadRec(r: Store.Recording) {
        val kinds = mutableListOf<Pair<String, String>>()
        if (r.video != null) kinds.add("mp4" to "MP4 · your video with the studio sound")
        kinds.add("m4a" to "M4A · sound only, smaller, plays everywhere")
        kinds.add("wav" to "WAV · sound only, full studio quality")
        AlertDialog.Builder(this)
            .setTitle("Download to your phone")
            .setItems(kinds.map { it.second }.toTypedArray()) { _, which ->
                val kind = kinds[which].first
                toast(if (kind == "m4a") "Making the M4A…" else "Saving…")
                thread(name = "karaoke-download") {
                    val msg = try {
                        "Saved to Downloads › Karaoke: " + store.download(r, kind)
                    } catch (e: Exception) {
                        "Could not download: ${e.message ?: "unknown error"}"
                    }
                    ui.post {
                        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareRec(r: Store.Recording) {
        val isVideo = r.videoUri != null
        val u = r.videoUri ?: r.mediaUri
        if (u == null) {
            toast("This recording is not in Music › Karaoke, so it can't be shared.")
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (isVideo) "video/mp4" else "audio/wav"
            putExtra(Intent.EXTRA_STREAM, u)
            putExtra(Intent.EXTRA_SUBJECT, "${r.song} (karaoke)")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    // ================================================================ view helpers

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private fun lp(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun weighted(w: Float = 1f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply { leftMargin = dp(3); rightMargin = dp(3) }

    private fun round(fill: Int, stroke: Int, r: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(r).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun column(vararg items: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(32), dp(16), dp(24))
        items.forEach { addView(it, lp(10)) }
    }

    private fun scroll(v: View): ScrollView = ScrollView(this).apply {
        setBackgroundColor(ink)
        addView(v)
    }

    private fun card(vararg items: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(panel, line, 12)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        items.forEachIndexed { i, v -> addView(v, lp(if (i == 0) 0 else 6)) }
    }

    private fun title(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 28f
        setTextColor(textColor)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun sub(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 14f
        setTextColor(mute)
    }

    private fun label(t: String): TextView = TextView(this).apply {
        text = t.uppercase()
        textSize = 11f
        setTextColor(faint)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.12f
    }

    private fun slider(max: Int, value: Int, onChange: (Int) -> Unit): SeekBar = SeekBar(this).apply {
        this.max = max
        progress = value.coerceIn(0, max)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun btn(caption: String, onClick: () -> Unit): Button = Button(this).apply {
        isAllCaps = false
        text = caption.uppercase()
        typeface = Typeface.DEFAULT_BOLD
        textSize = 13f
        letterSpacing = 0.06f
        minimumHeight = dp(48)
        styleBtn(this, false)
        setOnClickListener { onClick() }
    }

    private fun styleBtn(b: Button, on: Boolean) {
        b.background = round(if (on) amberSoft else panel2, if (on) amber else lineHi, 8)
        b.setTextColor(if (on) amber else textColor)
    }

    private fun styleRec(on: Boolean) {
        recBtn.text = if (on) "■ STOP" else "● RECORD"
        recBtn.background = round(if (on) red else redSoft, red, 8)
        recBtn.setTextColor(if (on) Color.WHITE else red)
    }

    private fun adapter(items: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            init { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(textColor); textSize = 15f; setPadding(dp(12), dp(12), dp(12), dp(12))
                }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(textColor); setBackgroundColor(panel2); setPadding(dp(14), dp(12), dp(14), dp(12))
                }
        }

    private fun setStatus(msg: String, good: Boolean) {
        statusText.text = msg
        statusText.setTextColor(if (good) go else mute)
    }

    private fun confirm(msg: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("Yes") { _, _ -> yes() }.setNegativeButton("No", null).show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun fmt(sec: Long): String = "%d:%02d".format(sec / 60, sec % 60)

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_SONGS = 2
        private const val REQ_LYRICS = 3
        private const val REQ_RESTORE = 4
        private const val REQ_CAM = 5
    }
}
