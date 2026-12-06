package com.tonixlab.app

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.webkit.PermissionRequest
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity(), Engine.Listener {
    private val ink = Color.parseColor("#0d0e11")
    private val panel2 = Color.parseColor("#22262e")
    private val panelFill = Color.parseColor("#1a1d23")
    private val line = Color.parseColor("#2b303a")
    private val lineHi = Color.parseColor("#3b4250")
    private val textColor = Color.parseColor("#ebe7de")
    private val mute = Color.parseColor("#9097a4")
    private val faint = Color.parseColor("#646a77")
    private val amber = Color.parseColor("#ffb340")
    private val amberSoft = Color.parseColor("#26ffb340")
    private val recColor = Color.parseColor("#ff4a3a")
    private val recSoft = Color.parseColor("#331a16")
    private val go = Color.parseColor("#3fcf8e")

    private lateinit var am: AudioManager
    private lateinit var inSpin: Spinner
    private lateinit var outSpin: Spinner
    private lateinit var startBtn: Button
    private lateinit var recBtn: Button
    private lateinit var loadBtn: Button
    private lateinit var playBtn: Button
    private lateinit var trackName: TextView
    private lateinit var trackTime: TextView
    private lateinit var trackVol: SeekBar
    private lateinit var selfSwitch: Switch
    private lateinit var selfVol: SeekBar
    private lateinit var alignBar: SeekBar
    private lateinit var alignText: TextView
    private lateinit var routeText: TextView
    private lateinit var statusText: TextView

    private var inputs: List<AudioDeviceInfo> = emptyList()
    private var outputs: List<AudioDeviceInfo> = emptyList()
    private var engine: Engine? = null
    private var song: TrackDecoder.Song? = null
    private var saving = false
    private var trackUri: Uri? = null
    private lateinit var bridge: StudioBridge
    private lateinit var recordView: View
    private var web: WebView? = null
    private var webLoaded = false
    private var pendingOpen: String? = null
    private var lastTakeId: String? = null
    private lateinit var editBtn: Button
    private lateinit var tabRec: Button
    private lateinit var tabStudio: Button
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPerm: PermissionRequest? = null
    private val ui = Handler(Looper.getMainLooper())

    private val prefs by lazy { getSharedPreferences("tonix", MODE_PRIVATE) }

    private val ticker = object : Runnable {
        override fun run() {
            updateTime()
            ui.postDelayed(this, 250)
        }
    }

    private val devCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (engine == null) refreshDevices()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val e = engine
            if (e != null && removed.any { r -> r.id == inputs.getOrNull(inSpin.selectedItemPosition)?.id }) {
                stopEngine()
                setStatus("Your mic was unplugged. Plug it back in, then tap Start monitor.", false)
            }
            if (engine == null) refreshDevices()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        bridge = StudioBridge(this)
        trackUri = prefs.getString("trackUri", null)?.let { Uri.parse(it) }

        inSpin = Spinner(this).apply { background = roundRect(panel2, lineHi, 8) }
        outSpin = Spinner(this).apply { background = roundRect(panel2, lineHi, 8) }
        val refresh = btn("Refresh devices") { refreshDevices() }

        loadBtn = btn("Load track") { pickTrack() }
        playBtn = btn("Play track") { togglePlay() }.apply { isEnabled = false }
        trackName = TextView(this).apply {
            text = "No track loaded"
            textSize = 15f
            setTextColor(textColor)
        }
        trackTime = TextView(this).apply {
            textSize = 13f
            setTextColor(mute)
            typeface = Typeface.MONOSPACE
        }
        trackVol = slider(100, prefs.getInt("trackVol", 80)) { v ->
            engine?.trackVol = v / 100f
            prefs.edit().putInt("trackVol", v).apply()
        }

        startBtn = btn("Start monitor") { toggleMonitor() }
        recBtn = btn("Record with track") { toggleRecord() }.apply { isEnabled = false }
        editBtn = btn("Add effects in Studio") { openInStudio(lastTakeId) }.apply { isEnabled = false }
        selfSwitch = Switch(this).apply {
            text = "Hear myself"
            textSize = 15f
            setTextColor(textColor)
            setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> engine?.hearSelf = on }
        }
        selfVol = slider(100, prefs.getInt("selfVol", 80)) { v ->
            engine?.selfVol = v / 100f
            prefs.edit().putInt("selfVol", v).apply()
        }
        alignText = TextView(this).apply {
            textSize = 13f
            setTextColor(mute)
        }
        // 0..500 on the bar = -100..+400 ms
        alignBar = slider(500, prefs.getInt("alignMs", 0) + 100) { v ->
            val ms = v - 100
            engine?.alignMs = ms
            prefs.edit().putInt("alignMs", ms).apply()
            showAlign()
        }
        showAlign()
        routeText = TextView(this).apply {
            textSize = 14f
            setTextColor(textColor)
            typeface = Typeface.MONOSPACE
        }
        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(mute)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "TONIX LAB"
                textSize = 32f
                setTextColor(textColor)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.07f
            })
            addView(TextView(this@MainActivity).apply {
                text = "VOCAL CHANNEL & RECORDER"
                textSize = 11f
                setTextColor(faint)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.14f
            })
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(40), dp(16), dp(24))
        }
        root.addView(header, lp(0))
        root.addView(
            panel(
                label("Mic (your USB or Type-C mic)"), inSpin,
                label("Earbuds (your wireless buds)"), outSpin,
                refresh
            ), lp(14)
        )
        root.addView(
            panel(
                label("Backing track"), trackName, trackTime, loadBtn, playBtn,
                label("Track volume in your buds"), trackVol
            ), lp(14)
        )
        root.addView(
            panel(
                startBtn, recBtn, selfSwitch,
                label("My voice level"), selfVol,
                label("Align"), alignBar, alignText,
                routeText, statusText, editBtn
            ), lp(14)
        )

        recordView = ScrollView(this).apply {
            setBackgroundColor(ink)
            addView(root)
        }
        val content = FrameLayout(this).apply { setBackgroundColor(ink) }
        content.addView(recordView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        tabRec = btn("Record") { showRecord() }
        tabStudio = btn("Studio") { showStudio() }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(panelFill)
            setPadding(dp(10), dp(8), dp(10), dp(10))
            addView(tabRec, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(5) })
            addView(tabStudio, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(5) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        studioHost = content
        markTab(false)

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        refreshDevices()
        am.registerAudioDeviceCallback(devCallback, ui)
        ui.post(ticker)
    }

    override fun onDestroy() {
        web?.destroy()
        web = null
        ui.removeCallbacks(ticker)
        am.unregisterAudioDeviceCallback(devCallback)
        engine?.stop()
        engine = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ track

    private fun pickTrack() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_TRACK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
            return
        }
        val uri: Uri = data?.data ?: return
        if (requestCode != REQ_TRACK || resultCode != RESULT_OK) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
        }
        trackUri = uri
        prefs.edit().putString("trackUri", uri.toString()).apply()
        val wasRunning = engine != null
        stopEngine()
        loadBtn.isEnabled = false
        playBtn.isEnabled = false
        trackName.text = "Loading…"
        setStatus("Reading the track…", false)
        thread(name = "tonix-decode") {
            try {
                val s = TrackDecoder.decode(this, uri)
                ui.post {
                    song = s
                    trackName.text = s.name
                    loadBtn.isEnabled = true
                    setStatus("Track ready. Tap Start monitor, then Play track or Record with track.", true)
                    if (wasRunning) toggleMonitor()
                    updateButtons()
                }
            } catch (e: Throwable) {
                ui.post {
                    trackName.text = song?.name ?: "No track loaded"
                    loadBtn.isEnabled = true
                    setStatus("Could not read that file: ${e.message ?: "unknown error"}", false)
                    updateButtons()
                }
            }
        }
    }

    private fun togglePlay() {
        val e = engine ?: return
        if (e.recording) return
        if (e.playing) e.pause() else e.play()
        ui.postDelayed({ updateButtons() }, 60)
    }

    private fun updateTime() {
        val s = song
        val e = engine
        if (s == null) {
            trackTime.text = ""
            return
        }
        val pos = (e?.songPos ?: 0).toDouble() / s.rate
        trackTime.text = "${fmt(pos)} / ${fmt(s.seconds)}"
        if (e != null && !e.recording) {
            val want = if (e.playing) "PAUSE TRACK" else "PLAY TRACK"
            if (playBtn.text != want) playBtn.text = want
        }
        if (e != null && e.recording && e.lastLatencyMs >= 0) {
            routeText.text = "MIC  ${e.inName()}\nEARBUDS  ${e.outName()}\nBUDS DELAY  ${e.lastLatencyMs} ms (fixed for you)"
        }
    }

    private fun fmt(sec: Double): String {
        val t = sec.toInt()
        return "%d:%02d".format(t / 60, t % 60)
    }

    // ------------------------------------------------------------ engine

    private fun toggleMonitor() {
        if (engine != null) {
            stopEngine()
            setStatus("Stopped.", false)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        val inDev = inputs.getOrNull(inSpin.selectedItemPosition)
        if (inDev == null) {
            setStatus("No mic selected. Plug in your mic and tap Refresh devices.", false)
            return
        }
        val outDev = outputs.getOrNull(outSpin.selectedItemPosition)
        try {
            val e = Engine(this, inDev, outDev, song, this)
            e.trackVol = trackVol.progress / 100f
            e.selfVol = selfVol.progress / 100f
            e.alignMs = alignBar.progress - 100
            e.start()
            engine = e
            selfSwitch.isChecked = e.hearSelf
            startBtn.text = "STOP"
            applyBtn(startBtn, true)
            routeText.text = "MIC  ${e.inName()}\nEARBUDS  ${e.outName()}"
            val bt = outDev != null && isBt(outDev.type)
            setStatus(
                when {
                    song == null -> "Monitoring. Load a track to sing along, or tap Record for voice only."
                    bt -> "Ready. Your voice is off in Bluetooth buds because they lag. Tap Record with track."
                    else -> "Ready. Tap Play track to rehearse or Record with track."
                }, true
            )
        } catch (ex: Exception) {
            setStatus("Could not start: ${ex.message}", false)
        }
        updateButtons()
    }

    private fun stopEngine() {
        val e = engine ?: return
        engine = null
        val wasRec = e.recording
        thread(name = "tonix-stop") {
            e.stop()
            if (wasRec) ui.post { setStatus("Stopped. The take was saved in the app folder.", true) }
        }
        startBtn.text = "START MONITOR"
        applyBtn(startBtn, false)
        routeText.text = ""
        updateButtons()
    }

    private fun toggleRecord() {
        val e = engine ?: return
        if (saving) return
        if (e.recording) {
            finishTake()
        } else {
            e.startTake()
            recBtn.text = "STOP RECORDING"
            applyBtn(recBtn, false, rec = true)
            playBtn.isEnabled = false
            setStatus(if (song != null) "Recording. The track starts from the top." else "Recording your voice.", true)
        }
    }

    override fun onSongEnded() {
        ui.post {
            val e = engine
            if (e != null && e.recording) finishTake() else updateButtons()
        }
    }

    private fun finishTake() {
        val e = engine ?: return
        saving = true
        recBtn.isEnabled = false
        setStatus("Saving the take…", false)
        thread(name = "tonix-save") {
            val take = try { e.stopTake() } catch (ex: Exception) { null }
            val names = mutableListOf<String>()
            if (take != null) {
                bridge.writeTakeInfo(take.vocal, if (song != null) trackUri else null, song?.name)
                publish(take.vocal)?.let { names.add(it) }
                take.mix?.let { m -> publish(m)?.let { names.add(it) } }
            }
            ui.post {
                saving = false
                if (take != null) {
                    lastTakeId = take.vocal.name.removeSuffix("_vocal.wav")
                    editBtn.isEnabled = true
                    if (webLoaded) web?.evaluateJavascript("window.tonixAppRefresh&&tonixAppRefresh()", null)
                }
                recBtn.text = "RECORD WITH TRACK"
                applyBtn(recBtn, false)
                updateButtons()
                when {
                    take == null -> setStatus("Nothing was recorded.", false)
                    names.isNotEmpty() -> setStatus("Saved to Music › TonixLab: ${names.joinToString(", ")}", true)
                    else -> setStatus("Saved: ${take.vocal.absolutePath}", true)
                }
            }
        }
    }

    /** Copies a take into the phone's Music › TonixLab folder so any player can open it. */
    private fun publish(f: File): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/TonixLab")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(col, values) ?: return null
            contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            f.name
        } catch (e: Exception) {
            null
        }
    }

    private fun updateButtons() {
        val e = engine
        recBtn.isEnabled = e != null && !saving
        recBtn.text = if (e?.recording == true) "STOP RECORDING" else if (song != null) "RECORD WITH TRACK" else "RECORD"
        playBtn.isEnabled = e != null && song != null && !e.recording
        if (e == null || !e.playing) playBtn.text = "PLAY TRACK"
    }

    private fun showAlign() {
        val ms = alignBar.progress - 100
        alignText.text = when {
            ms == 0 -> "Auto. If your voice sounds late on the take, slide right."
            ms > 0 -> "Auto + $ms ms earlier"
            else -> "Auto ${ms} ms (later)"
        }
    }

    // ------------------------------------------------------------ studio (the website Studio inside the app)

    private lateinit var studioHost: FrameLayout

    private fun markTab(studio: Boolean) {
        applyBtn(tabRec, !studio)
        applyBtn(tabStudio, studio)
    }

    private fun showRecord() {
        web?.let {
            it.evaluateJavascript("window.tonixAppPause&&tonixAppPause()", null)
            it.visibility = View.GONE
        }
        recordView.visibility = View.VISIBLE
        markTab(false)
    }

    private fun showStudio() {
        // One audio path at a time: the Record tab's engine lets go of the mic and buds.
        if (engine?.recording == true) {
            setStatus("Stop recording before opening the Studio.", false)
            return
        }
        stopEngine()
        val w = web ?: makeWeb()
        recordView.visibility = View.GONE
        w.visibility = View.VISIBLE
        markTab(true)
        if (webLoaded) w.evaluateJavascript("window.tonixAppRefresh&&tonixAppRefresh()", null)
    }

    private fun openInStudio(id: String?) {
        if (id == null) return
        pendingOpen = id
        showStudio()
        if (webLoaded) runPendingOpen()
    }

    private fun runPendingOpen() {
        val id = pendingOpen ?: return
        pendingOpen = null
        val safe = id.replace(Regex("[^A-Za-z0-9_]"), "")
        web?.evaluateJavascript("window.tonixAppOpenTake&&tonixAppOpenTake('$safe')", null)
    }

    private fun makeWeb(): WebView {
        val w = WebView(this)
        w.setBackgroundColor(ink)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.addJavascriptInterface(bridge, "TonixApp")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                bridge.intercept(request.url.toString())

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == "ajg1915.github.io") return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (e: Exception) {
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                webLoaded = true
                runPendingOpen()
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                ui.post { handleWebPermission(request) }
            }
        }
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        bridge.intercept(request.url.toString())
                })
            } catch (e: Exception) {
            }
        }
        studioHost.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web = w
        webLoaded = false
        w.loadUrl(STUDIO_URL)
        return w
    }

    private fun neededPerms(req: PermissionRequest): List<String> {
        val out = mutableListOf<String>()
        if (req.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) out.add(Manifest.permission.RECORD_AUDIO)
        if (req.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) out.add(Manifest.permission.CAMERA)
        return out
    }

    private fun handleWebPermission(req: PermissionRequest) {
        val missing = neededPerms(req).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            req.grant(req.resources)
        } else {
            pendingWebPerm?.deny()
            pendingWebPerm = req
            requestPermissions(missing.toTypedArray(), REQ_WEB_PERM)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_WEB_PERM) return
        val req = pendingWebPerm ?: return
        pendingWebPerm = null
        val ok = neededPerms(req).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (ok) req.grant(req.resources) else req.deny()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.visibility == View.VISIBLE) {
            if (w.canGoBack()) w.goBack() else showRecord()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ------------------------------------------------------------ devices

    private fun refreshDevices() {
        val prevIn = inputs.getOrNull(inSpin.selectedItemPosition)?.id
        val prevOut = outputs.getOrNull(outSpin.selectedItemPosition)?.id
        inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { isInput(it.type) }
            .sortedByDescending { inScore(it.type) }
        outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isOutput(it.type) }
            .sortedByDescending { outScore(it.type) }
        inSpin.adapter = StyledAdapter(inputs.map { devName(it) })
        outSpin.adapter = StyledAdapter(outputs.map { devName(it) })
        // Keep what the user picked; otherwise the best guess (USB mic, Bluetooth buds) is first.
        inputs.indexOfFirst { it.id == prevIn }.takeIf { it >= 0 }?.let { inSpin.setSelection(it) }
        outputs.indexOfFirst { it.id == prevOut }.takeIf { it >= 0 }?.let { outSpin.setSelection(it) }
        val hasUsb = inputs.any { inScore(it.type) >= 3 }
        val hasBt = outputs.any { isBt(it.type) }
        setStatus(
            when {
                inputs.isEmpty() -> "No mic found. Plug in your USB or Type-C mic, then tap Refresh devices."
                !hasUsb -> "Plug in your Type-C mic. Only the phone mic is showing."
                !hasBt -> "Connect your wireless buds in Bluetooth settings. They will show up here."
                else -> "Mic and buds found. Load a track, then tap Start monitor."
            }, hasUsb && hasBt
        )
    }

    private fun inScore(t: Int): Int = when (t) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 3
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> 2
        else -> 0
    }

    private fun outScore(t: Int): Int = when {
        isBt(t) -> 3
        t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
        t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 0
        else -> 1
    }

    private fun isBt(t: Int): Boolean =
        t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == Engine.TYPE_BLE_HEADSET || t == Engine.TYPE_BLE_SPEAKER

    private fun isInput(t: Int): Boolean =
        t == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
        t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
        t == AudioDeviceInfo.TYPE_USB_DEVICE ||
        t == AudioDeviceInfo.TYPE_USB_HEADSET ||
        t == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
        t == AudioDeviceInfo.TYPE_LINE_ANALOG ||
        t == AudioDeviceInfo.TYPE_LINE_DIGITAL

    // Bluetooth "SCO" (call mode) is left out on purpose: it would drop the buds to phone-call quality.
    private fun isOutput(t: Int): Boolean =
        isBt(t) ||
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
            inScore(d.type) == 3 -> "USB or Type-C"
            isBt(d.type) -> "Bluetooth"
            d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone mic"
            d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired"
            else -> "Other"
        }
        val name = d.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Device"
        return "$name ($kind)"
    }

    // ------------------------------------------------------------ views

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private fun lp(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
        }

    private fun roundRect(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun panel(vararg items: View): LinearLayout {
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(panelFill, line, 12)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        items.forEach { p.addView(it, lp(10)) }
        return p
    }

    private fun label(caption: String): TextView = TextView(this).apply {
        this.text = caption.uppercase()
        textSize = 11f
        setTextColor(faint)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.14f
    }

    private fun slider(max: Int, value: Int, onChange: (Int) -> Unit): SeekBar = SeekBar(this).apply {
        this.max = max
        progress = value.coerceIn(0, max)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) onChange(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun btn(caption: String, onClick: () -> Unit): Button = Button(this).apply {
        isAllCaps = false
        this.text = caption.uppercase()
        typeface = Typeface.DEFAULT_BOLD
        textSize = 13f
        letterSpacing = 0.08f
        minimumHeight = dp(48)
        applyBtn(this, false)
        setOnClickListener { onClick() }
    }

    private fun applyBtn(b: Button, on: Boolean, rec: Boolean = false) {
        val active = on || rec
        val col = when {
            rec -> recColor
            on -> amber
            else -> textColor
        }
        val fill = when {
            rec -> recSoft
            on -> amberSoft
            else -> panel2
        }
        b.background = roundRect(fill, if (active) col else lineHi, 8)
        b.setTextColor(col)
    }

    private fun setStatus(msg: String, good: Boolean) {
        statusText.text = msg
        statusText.setTextColor(if (good) go else mute)
    }

    private inner class StyledAdapter(items: List<String>) :
        ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_item, items) {
        init {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = super.getView(position, convertView, parent) as TextView
            tv.setTextColor(textColor)
            tv.textSize = 15f
            tv.setPadding(dp(12), dp(12), dp(12), dp(12))
            return tv
        }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = super.getDropDownView(position, convertView, parent) as TextView
            tv.setTextColor(textColor)
            tv.setBackgroundColor(panel2)
            tv.setPadding(dp(14), dp(12), dp(14), dp(12))
            return tv
        }
    }

    companion object {
        private const val REQ_TRACK = 7
        private const val REQ_FILE = 8
        private const val REQ_WEB_PERM = 9
        private const val STUDIO_URL = "https://ajg1915.github.io/Tonix-Lab/studio.html"
    }
}
