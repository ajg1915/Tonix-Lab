package com.tonixlab.karaoke

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Puts the camera clip and the finished karaoke mix (your voice with its effect over the song)
 * together into one MP4, lined up so your lips match your voice.
 */
object Video {
    /**
     * [clipStartNanos] is when the camera's first frame was taken; [mixZeroNanos] is the moment
     * that the mix's first sample belongs to. Both are on the System.nanoTime clock.
     */
    fun make(clip: File, rotation: Int, clipStartNanos: Long, mix: File, mixZeroNanos: Long, out: File, tmpDir: File, progress: (Float) -> Unit = {}) {
        var videoLeadUs = 0L
        var audioLeadUs = 0L
        if (mixZeroNanos > 0L && clipStartNanos > 0L && kotlin.math.abs(clipStartNanos - mixZeroNanos) < 5_000_000_000L) {
            val base = minOf(clipStartNanos, mixZeroNanos)
            videoLeadUs = (clipStartNanos - base) / 1000
            audioLeadUs = (mixZeroNanos - base) / 1000
        }
        val aac = File(tmpDir, out.nameWithoutExtension + "_audio.m4a")
        try {
            Aac.encode(mix, aac) { f -> progress(f * 0.85f) }
            mux(clip, rotation, videoLeadUs, aac, audioLeadUs, out)
            progress(1f)
        } finally {
            aac.delete()
        }
    }

    private fun track(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }

    private fun mux(clip: File, rotation: Int, videoLeadUs: Long, audio: File, audioLeadUs: Long, out: File) {
        val ve = MediaExtractor()
        val ae = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            ve.setDataSource(clip.absolutePath)
            ae.setDataSource(audio.absolutePath)
            val vi = track(ve, "video/")
            val ai = track(ae, "audio/")
            if (vi < 0) throw IllegalStateException("The camera clip has no video")
            if (ai < 0) throw IllegalStateException("The mix has no sound")
            ve.selectTrack(vi)
            ae.selectTrack(ai)
            val vf = ve.getTrackFormat(vi)
            val af = ae.getTrackFormat(ai)

            out.delete()
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            m.setOrientationHint(rotation)
            val vt = m.addTrack(vf)
            val at = m.addTrack(af)
            m.start()
            started = true

            fun maxIn(f: MediaFormat) = if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val buf = ByteBuffer.allocate(maxOf(maxIn(vf), maxIn(af), 4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            var vDone = false
            var aDone = false
            while (!vDone || !aDone) {
                val vt0 = if (vDone) -1L else ve.sampleTime
                val at0 = if (aDone) -1L else ae.sampleTime
                if (vt0 < 0) vDone = true
                if (at0 < 0) aDone = true
                if (vDone && aDone) break
                val useVideo = !vDone && (aDone || vt0 + videoLeadUs <= at0 + audioLeadUs)
                val ex = if (useVideo) ve else ae
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) {
                    if (useVideo) vDone = true else aDone = true
                    continue
                }
                var flags = 0
                if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                info.set(0, n, (if (useVideo) vt0 + videoLeadUs else at0 + audioLeadUs), flags)
                m.writeSampleData(if (useVideo) vt else at, buf, info)
                ex.advance()
            }
        } finally {
            ve.release()
            ae.release()
            try { if (started) muxer?.stop() } catch (e: Exception) { }
            muxer?.release()
        }
    }
}
