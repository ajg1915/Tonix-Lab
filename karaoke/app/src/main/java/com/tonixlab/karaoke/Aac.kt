package com.tonixlab.karaoke

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns one of the app's WAV recordings into an M4A (AAC) file with Android's own encoder. */
object Aac {
    fun encode(wav: File, out: File, bitRate: Int = 192_000, progress: (Float) -> Unit = {}) {
        RandomAccessFile(wav, "r").use { inp ->
            val hdr = ByteArray(44)
            inp.readFully(hdr)
            val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            val ch = hb.getShort(22).toInt()
            val rate = hb.getInt(24)
            val dataLen = inp.length() - 44
            val frameBytes = 2 * ch

            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            out.delete()
            val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var muxing = false
            val info = MediaCodec.BufferInfo()
            val chunk = ByteArray(65536)
            var fed = 0L
            var inDone = false
            var outDone = false
            var lastPct = -1
            try {
                while (!outDone) {
                    // Feed every free input buffer, without waiting long.
                    while (!inDone) {
                        val ii = codec.dequeueInputBuffer(if (fed == 0L) 10_000 else 2_000)
                        if (ii < 0) break
                        val buf = codec.getInputBuffer(ii)!!
                        buf.clear()
                        val room = minOf(buf.remaining(), chunk.size) / frameBytes * frameBytes
                        val left = dataLen - fed
                        val n = minOf(room.toLong(), left).toInt()
                        val pts = (fed / frameBytes) * 1_000_000L / rate
                        if (n <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            inp.readFully(chunk, 0, n)
                            buf.put(chunk, 0, n)
                            codec.queueInputBuffer(ii, 0, n, pts, 0)
                            fed += n
                        }
                    }
                    // Collect everything the encoder has ready.
                    while (true) {
                        val oi = codec.dequeueOutputBuffer(info, if (inDone) 10_000 else 0)
                        if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxing = true
                        } else if (oi >= 0) {
                            val ob = codec.getOutputBuffer(oi)!!
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && muxing) {
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                muxer.writeSampleData(track, ob, info)
                            }
                            codec.releaseOutputBuffer(oi, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outDone = true
                                break
                            }
                        }
                    }
                    if (dataLen > 0) {
                        val pct = (fed * 100 / dataLen).toInt()
                        if (pct != lastPct) { lastPct = pct; progress(pct / 100f) }
                    }
                }
            } finally {
                try { codec.stop() } catch (e: Exception) { }
                codec.release()
                try { if (muxing) muxer.stop() } catch (e: Exception) { }
                muxer.release()
            }
        }
    }
}
