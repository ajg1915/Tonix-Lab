package com.tonixlab.karaoke

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteOrder

/**
 * Decodes a song (MP3, M4A/AAC, WAV, OGG, FLAC: anything the phone can play)
 * into 16-bit stereo PCM held in memory, using Android's own MediaCodec.
 */
object TrackDecoder {

    class Song(val pcm: ShortArray, val rate: Int, val name: String) {
        /** Length in frames (one frame = left + right sample). */
        val frames: Int get() = pcm.size / 2
        val seconds: Double get() = frames.toDouble() / rate
    }

    fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val s = c.getString(0)
                    if (!s.isNullOrBlank()) return s
                }
            }
        } catch (e: Exception) {
        }
        return uri.lastPathSegment ?: "Track"
    }

    fun decode(ctx: Context, uri: Uri): Song {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var trackIdx = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                trackIdx = i
                fmt = f
                break
            }
        }
        if (trackIdx < 0 || fmt == null) {
            ex.release()
            throw IllegalArgumentException("That file has no audio the phone can read.")
        }
        ex.selectTrack(trackIdx)
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()

        // Growable stereo buffer.
        var out = ShortArray(rate * 2 * 60)
        var len = 0
        fun ensure(extra: Int) {
            if (len + extra > out.size) {
                var n = out.size * 2
                while (n < len + extra) n *= 2
                out = out.copyOf(n)
            }
        }

        val info = MediaCodec.BufferInfo()
        var inDone = false
        var outDone = false
        try {
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (oi >= 0) {
                    if (info.size > 0) {
                        val bb = codec.getOutputBuffer(oi)!!
                        bb.position(info.offset)
                        bb.limit(info.offset + info.size)
                        val sb = bb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val samples = sb.remaining()
                        val ch = if (channels < 1) 1 else channels
                        val frames = samples / ch
                        ensure(frames * 2)
                        for (f in 0 until frames) {
                            val l = sb.get(f * ch)
                            val r = if (ch >= 2) sb.get(f * ch + 1) else l
                            out[len++] = l
                            out[len++] = r
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (e: Exception) {
            }
            codec.release()
            ex.release()
        }
        if (len == 0) throw IllegalArgumentException("That file decoded to silence.")
        return Song(out.copyOf(len), rate, displayName(ctx, uri))
    }
}
