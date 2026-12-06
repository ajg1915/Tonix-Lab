package com.tonixlab.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Native audio path.
 *
 *  - The mic is opened on the chosen input (your USB / Type-C mic).
 *  - The backing track (and, if wanted, your own voice) is played on the
 *    chosen output (your Bluetooth earbuds), in stereo.
 *  - Takes are lined up with the track using the playback and capture
 *    timestamps, so the Bluetooth delay does not make your vocal land late.
 *    "Align" adds a manual nudge on top.
 *
 * Playback and capture run on separate threads so a slow Bluetooth buffer
 * never makes the mic drop audio.
 */
class Engine(
    private val ctx: Context,
    private val inDev: AudioDeviceInfo,
    private val outDev: AudioDeviceInfo?,
    private val song: TrackDecoder.Song?,
    private val listener: Listener
) {
    interface Listener {
        /** Called from an audio thread when the song reaches its end. */
        fun onSongEnded()
    }

    class Take(val vocal: File, val mix: File?)

    val rate: Int = song?.rate ?: 48000
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var playTh: Thread? = null
    private var micTh: Thread? = null

    @Volatile private var running = false

    // ---- user controls (set from the UI thread) ----
    @Volatile var trackVol = 0.8f
    @Volatile var hearSelf = false
    @Volatile var selfVol = 0.8f
    /** Manual nudge in ms. Positive moves your vocal earlier against the track. */
    @Volatile var alignMs = 0

    // ---- song transport (owned by the playback thread) ----
    @Volatile var songPos = 0
        private set
    @Volatile var playing = false
        private set
    @Volatile private var wantPlay = false
    @Volatile private var wantRecord = false
    @Volatile private var seekTo = -1

    // ---- sync between threads ----
    @Volatile private var framesWritten = 0L
    @Volatile private var tsFrame = -1L
    @Volatile private var tsNanos = 0L
    @Volatile private var anchorWritten = 0L
    @Volatile private var anchorSong = 0
    @Volatile private var armed = false

    // ---- recording (owned by the mic thread) ----
    @Volatile var recording = false
        private set
    private var file: RandomAccessFile? = null
    private var vocalFile: File? = null
    private var dataBytes = 0L
    private var recStartSong = 0
    private var micDelta = 0L
    private var deltaReady = false
    @Volatile var lastLatencyMs = -1
        private set

    // ---- own-voice monitor ring (mic thread writes, playback thread reads) ----
    private val ring = ShortArray(48000)
    @Volatile private var ringW = 0L
    @Volatile private var ringR = 0L

    private val isBtOut: Boolean
        get() {
            val t = (track?.routedDevice ?: outDev)?.type ?: return false
            return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == TYPE_BLE_HEADSET || t == TYPE_BLE_SPEAKER
        }

    fun inName(): String = (rec?.routedDevice ?: inDev).productName?.toString() ?: "Unknown"
    fun outName(): String = (track?.routedDevice ?: outDev)?.productName?.toString() ?: "System default"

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
        hearSelf = !isBtOut
        playTh = thread(name = "tonix-play", priority = Thread.MAX_PRIORITY) { playLoop(t) }
        micTh = thread(name = "tonix-mic", priority = Thread.MAX_PRIORITY) { micLoop(r) }
    }

    // ------------------------------------------------------------ transport

    fun play() { if (song != null) wantPlay = true }
    fun pause() { wantPlay = false }
    fun seekFrame(f: Int) { if (song != null) seekTo = f.coerceIn(0, song.frames) }

    /** Starts the song from the top and records your voice in time with it. */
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
        val block = rate / 100 * 2 // 20 ms
        val out = ShortArray(block * 2)
        val ts = AudioTimestamp()
        var lastTs = 0L
        while (running) {
            val s = song
            val sk = seekTo
            if (sk >= 0) { songPos = sk; seekTo = -1 }
            if (wantRecord) {
                // Mark which written frame carries the first song frame of the take.
                anchorWritten = framesWritten
                anchorSong = songPos
                wantRecord = false
                armed = true
            }
            playing = wantPlay && s != null && songPos < s.frames
            val tv = trackVol
            val hs = hearSelf
            val sv = selfVol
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
        while (running) {
            val n = r.read(buf, 0, buf.size)
            if (n < 0) break
            if (n == 0) continue
            val readEnd = System.nanoTime()

            // Feed the own-voice monitor.
            for (i in 0 until n) {
                ring[(ringW % ring.size).toInt()] = buf[i]
                ringW++
            }
            if (ringW - ringR > ring.size / 2) ringR = ringW - block

            val firstFrame = micFrames
            micFrames += n

            if (armed && !recording) {
                beginFile()
                deltaReady = false
                armed = false
            }
            if (!recording) continue

            if (!deltaReady) {
                // When was the first frame of this block captured?
                var capNanos = readEnd - n * 1_000_000_000L / rate - 10_000_000L
                if (Build.VERSION.SDK_INT >= 24) {
                    try {
                        if (r.getTimestamp(mts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                            capNanos = mts.nanoTime + (firstFrame - mts.framePosition) * 1_000_000_000L / rate
                        }
                    } catch (e: Exception) {
                    }
                }
                // Which written frame was in your ears at that moment?
                val heardWritten = if (tsFrame > 0) {
                    tsFrame + (capNanos - tsNanos) * rate / 1_000_000_000L
                } else {
                    val guessMs = if (isBtOut) 220 else 40
                    framesWritten - (track?.bufferSizeInFrames ?: 0) - guessMs.toLong() * rate / 1000
                }
                lastLatencyMs = ((framesWritten - heardWritten) * 1000 / rate).toInt()
                micDelta = if (song == null) {
                    -firstFrame // voice only: nothing to line up with
                } else {
                    (heardWritten - anchorWritten) - firstFrame - alignMs.toLong() * rate / 1000
                }
                deltaReady = true
            }

            // Vocal index of each mic frame = micFrame + delta. Write from index 0 on.
            val startIdx = firstFrame + micDelta
            var from = 0
            if (startIdx < 0) from = (-startIdx).toInt().coerceAtMost(n)
            if (from >= n) continue
            if (startIdx + from > dataBytes / 2) {
                // Gap before the vocal starts: pad with silence so it stays in time.
                val pad = (startIdx + from - dataBytes / 2).toInt()
                writeSilence(pad)
            }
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
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Tonix")
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(dir, "take_${stamp}_vocal.wav")
        val raf = RandomAccessFile(f, "rw")
        raf.setLength(0)
        raf.write(wavHeader(0L, 1))
        synchronized(this) {
            file = raf
            vocalFile = f
            dataBytes = 0L
            recStartSong = anchorSong
            recording = true
        }
    }

    /** Ends the take. Builds the mix file too (vocal + track) when a song is loaded. */
    fun stopTake(): Take? {
        wantRecord = false
        armed = false
        wantPlay = false
        val vf: File
        val vocalBytes: Long
        synchronized(this) {
            if (!recording) return null
            recording = false
            val raf = file ?: return null
            raf.seek(0)
            raf.write(wavHeader(dataBytes, 1))
            raf.close()
            file = null
            vf = vocalFile ?: return null
            vocalBytes = dataBytes
        }
        val s = song ?: return Take(vf, null)
        val mixF = File(vf.parentFile, vf.name.replace("_vocal.wav", "_mix.wav"))
        writeMix(vf, vocalBytes / 2, s, recStartSong, mixF)
        return Take(vf, mixF)
    }

    private fun writeMix(vocal: File, vFrames: Long, s: TrackDecoder.Song, start: Int, out: File) {
        val tv = trackVol
        RandomAccessFile(vocal, "r").use { vin ->
            RandomAccessFile(out, "rw").use { mo ->
                mo.setLength(0)
                mo.write(wavHeader(vFrames * 4, 2))
                vin.seek(44)
                val chunk = 4096
                val vb = ByteArray(chunk * 2)
                var done = 0L
                while (done < vFrames) {
                    val want = minOf(chunk.toLong(), vFrames - done).toInt()
                    vin.readFully(vb, 0, want * 2)
                    val vs = ByteBuffer.wrap(vb, 0, want * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val ob = ByteBuffer.allocate(want * 4).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until want) {
                        val v = vs.get(i).toFloat()
                        val p = start + done + i
                        var l = v
                        var r = v
                        if (p < s.frames) {
                            l += s.pcm[(p * 2).toInt()] * tv
                            r += s.pcm[(p * 2 + 1).toInt()] * tv
                        }
                        ob.putShort(clip(l))
                        ob.putShort(clip(r))
                    }
                    mo.write(ob.array())
                    done += want
                }
            }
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

    private fun wavHeader(dataLen: Long, ch: Int): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray())
        h.putInt((36 + dataLen).toInt())
        h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray())
        h.putInt(16)
        h.putShort(1)
        h.putShort(ch.toShort())
        h.putInt(rate)
        h.putInt(rate * 2 * ch)
        h.putShort((2 * ch).toShort())
        h.putShort(16)
        h.put("data".toByteArray())
        h.putInt(dataLen.toInt())
        return h.array()
    }

    companion object {
        // Bluetooth LE Audio earbuds (Android 12+ / 13+).
        const val TYPE_BLE_HEADSET = 26
        const val TYPE_BLE_SPEAKER = 27
    }
}
