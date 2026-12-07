package com.tonixlab.karaoke

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Karaoke audio path.
 *
 *  - Mic from the chosen input (your USB / Type-C mic).
 *  - Song (and, if wanted, your own voice with effects) to the chosen output
 *    (your wireless buds), in stereo.
 *  - The take is lined up with the song using playback and capture timestamps,
 *    so the Bluetooth delay does not make your voice land late. "Align" adds a nudge.
 *  - The vocal is saved dry; effects and the song are added when the mix is made.
 */
class Engine(
    private val ctx: Context,
    private val inDev: AudioDeviceInfo,
    private val outDev: AudioDeviceInfo?,
    private val song: TrackDecoder.Song?,
    private val recDir: File,
    private val listener: Listener
) {
    interface Listener {
        /** Called from an audio thread when the song reaches its end. */
        fun onSongEnded()
    }

    /** [zeroNanos] is when the take's first sample happened, on the System.nanoTime clock (for lining up video). */
    class Take(val vocal: File, val startSong: Int, val frames: Long, val zeroNanos: Long)

    val rate: Int = song?.rate ?: 48000
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var playTh: Thread? = null
    private var micTh: Thread? = null

    @Volatile private var running = false

    // ---- controls (set from the UI thread) ----
    @Volatile var trackVol = 0.8f
    @Volatile var hearSelf = false
    @Volatile var selfVol = 0.8f
    /** Your voice level (1 = as recorded). Used for what you hear; the mix uses the same level. */
    @Volatile var micGain = 1f
    @Volatile var alignMs = 0
    @Volatile var fxPreset: Fx.Preset = Fx.PRESETS[1]

    // ---- transport (owned by the playback thread) ----
    @Volatile var songPos = 0
        private set
    @Volatile var playing = false
        private set
    @Volatile private var wantPlay = false
    @Volatile private var wantRecord = false
    @Volatile private var seekTo = -1

    // ---- sync ----
    @Volatile private var framesWritten = 0L
    @Volatile private var tsFrame = -1L
    @Volatile private var tsNanos = 0L
    @Volatile private var anchorWritten = 0L
    @Volatile private var anchorSong = 0
    @Volatile private var armed = false

    // ---- recording (mic thread) ----
    @Volatile var recording = false
        private set
    private var file: RandomAccessFile? = null
    private var vocalFile: File? = null
    private var dataBytes = 0L
    private var recStartSong = 0
    private var micDelta = 0L
    private var deltaReady = false
    @Volatile private var takeZero = 0L
    @Volatile var lastLatencyMs = -1
        private set

    // ---- own-voice monitor ring ----
    private val ring = FloatArray(48000)
    @Volatile private var ringW = 0L
    @Volatile private var ringR = 0L

    val isBtOut: Boolean
        get() = isBt((track?.routedDevice ?: outDev)?.type ?: -1)

    fun inName(): String = (rec?.routedDevice ?: inDev).productName?.toString() ?: "Unknown"
    fun outName(): String = (track?.routedDevice ?: outDev)?.productName?.toString() ?: "Phone default"

    fun start() {
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION

        val inMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, enc)
        val r = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(enc).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(inMin * 8, rate))
            .build()
        r.setPreferredDevice(inDev)

        val outMin = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, enc)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(enc).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(outMin * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        outDev?.let { t.setPreferredDevice(it) }

        rec = r
        track = t
        running = true
        r.startRecording()
        t.play()
        playTh = thread(name = "karaoke-play", priority = Thread.MAX_PRIORITY) { playLoop(t) }
        micTh = thread(name = "karaoke-mic", priority = Thread.MAX_PRIORITY) { micLoop(r) }
    }

    fun play() { if (song != null && !recording) wantPlay = true }
    fun pause() { if (!recording) wantPlay = false }
    fun seekFrame(f: Int) { if (song != null && !recording) seekTo = f.coerceIn(0, song.frames) }

    /** Starts the song from the top and records in time with it. */
    fun startTake() {
        recording = false
        armed = false
        wantRecord = true
        if (song != null) {
            seekTo = 0
            wantPlay = true
        }
    }

    // ------------------------------------------------------------ playback thread

    private fun playLoop(t: AudioTrack) {
        val block = rate / 50 // 20 ms
        val out = ShortArray(block * 2)
        val ts = AudioTimestamp()
        var lastTs = 0L
        while (running) {
            val s = song
            val sk = seekTo
            if (sk >= 0) { songPos = sk; seekTo = -1 }
            if (wantRecord) {
                anchorWritten = framesWritten
                anchorSong = songPos
                wantRecord = false
                armed = true
            }
            playing = wantPlay && s != null && songPos < s.frames
            val tv = trackVol
            val hs = hearSelf
            val sv = selfVol * 32767f
            for (i in 0 until block) {
                var l = 0f
                var r = 0f
                if (playing && s != null) {
                    val p = songPos + i
                    if (p < s.frames) {
                        l = s.pcm[p * 2] * tv
                        r = s.pcm[p * 2 + 1] * tv
                    }
                }
                if (hs) {
                    if (ringR < ringW) {
                        val m = ring[(ringR % ring.size).toInt()] * sv
                        ringR++
                        l += m
                        r += m
                    }
                } else {
                    ringR = ringW
                }
                out[i * 2] = clip(l)
                out[i * 2 + 1] = clip(r)
            }
            if (playing && s != null) {
                songPos = minOf(songPos + block, s.frames)
                if (songPos >= s.frames) {
                    wantPlay = false
                    playing = false
                    listener.onSongEnded()
                }
            }
            val n = t.write(out, 0, out.size)
            if (n < 0) break
            framesWritten += (n / 2).toLong()

            val now = System.nanoTime()
            if (now - lastTs > 100_000_000L) {
                lastTs = now
                try {
                    if (t.getTimestamp(ts) && ts.framePosition > 0) {
                        tsFrame = ts.framePosition
                        tsNanos = ts.nanoTime
                    }
                } catch (e: Exception) {
                }
            }
        }
    }

    // ------------------------------------------------------------ mic thread

    private fun micLoop(r: AudioRecord) {
        val block = rate / 100 // 10 ms
        val buf = ShortArray(block)
        val mts = AudioTimestamp()
        var micFrames = 0L
        var monFx = Fx(rate, fxPreset)
        while (running) {
            val n = r.read(buf, 0, buf.size)
            if (n < 0) break
            if (n == 0) continue
            val readEnd = System.nanoTime()

            if (hearSelf) {
                val want = fxPreset
                if (monFx.preset !== want) monFx = Fx(rate, want)
                for (i in 0 until n) {
                    ring[(ringW % ring.size).toInt()] = monFx.process(buf[i] / 32768f) * micGain
                    ringW++
                }
                if (ringW - ringR > ring.size / 2) ringR = ringW - block
            }

            val firstFrame = micFrames
            micFrames += n

            if (armed && !recording) {
                beginFile()
                deltaReady = false
                armed = false
            }
            if (!recording) continue

            if (!deltaReady) {
                var capNanos = readEnd - n * 1_000_000_000L / rate - 10_000_000L
                try {
                    if (r.getTimestamp(mts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                        capNanos = mts.nanoTime + (firstFrame - mts.framePosition) * 1_000_000_000L / rate
                    }
                } catch (e: Exception) {
                }
                val heardWritten = if (tsFrame > 0) {
                    tsFrame + (capNanos - tsNanos) * rate / 1_000_000_000L
                } else {
                    val guessMs = if (isBtOut) 220 else 40
                    framesWritten - (track?.bufferSizeInFrames ?: 0) - guessMs.toLong() * rate / 1000
                }
                lastLatencyMs = ((framesWritten - heardWritten) * 1000 / rate).toInt()
                micDelta = if (song == null) {
                    -firstFrame
                } else {
                    (heardWritten - anchorWritten) - firstFrame - alignMs.toLong() * rate / 1000
                }
                takeZero = capNanos - (firstFrame + micDelta) * 1_000_000_000L / rate
                deltaReady = true
            }

            val startIdx = firstFrame + micDelta
            var from = 0
            if (startIdx < 0) from = (-startIdx).toInt().coerceAtMost(n)
            if (from >= n) continue
            if (startIdx + from > dataBytes / 2) writeSilence((startIdx + from - dataBytes / 2).toInt())
            val cnt = n - from
            val bb = ByteBuffer.allocate(cnt * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in from until n) bb.putShort(buf[i])
            synchronized(this) {
                file?.write(bb.array())
                dataBytes += (cnt * 2).toLong()
            }
        }
    }

    private fun writeSilence(frames: Int) {
        if (frames <= 0) return
        synchronized(this) {
            file?.write(ByteArray(frames * 2))
            dataBytes += (frames * 2).toLong()
        }
    }

    private fun beginFile() {
        recDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(recDir, "rec_${stamp}_vocal.wav")
        val raf = RandomAccessFile(f, "rw")
        raf.setLength(0)
        raf.write(Wav.header(0L, 1, rate))
        synchronized(this) {
            file = raf
            vocalFile = f
            dataBytes = 0L
            takeZero = 0L
            recStartSong = anchorSong
            recording = true
        }
    }

    /** Ends the take and returns the dry vocal, or null if nothing was recorded. */
    fun stopTake(): Take? {
        wantRecord = false
        armed = false
        wantPlay = false
        synchronized(this) {
            if (!recording) return null
            recording = false
            val raf = file ?: return null
            raf.seek(0)
            raf.write(Wav.header(dataBytes, 1, rate))
            raf.close()
            file = null
            val vf = vocalFile ?: return null
            return Take(vf, recStartSong, dataBytes / 2, takeZero)
        }
    }

    fun stop() {
        running = false
        playTh?.join(1500)
        micTh?.join(1500)
        if (recording) {
            try { stopTake() } catch (e: Exception) { }
        }
        try { rec?.stop() } catch (e: Exception) { }
        rec?.release()
        rec = null
        try { track?.stop() } catch (e: Exception) { }
        track?.release()
        track = null
    }

    private fun clip(v: Float): Short = when {
        v > 32767f -> Short.MAX_VALUE
        v < -32768f -> Short.MIN_VALUE
        else -> v.toInt().toShort()
    }

    companion object {
        const val TYPE_BLE_HEADSET = 26
        const val TYPE_BLE_SPEAKER = 27
        fun isBt(t: Int): Boolean =
            t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == TYPE_BLE_HEADSET || t == TYPE_BLE_SPEAKER
    }
}
