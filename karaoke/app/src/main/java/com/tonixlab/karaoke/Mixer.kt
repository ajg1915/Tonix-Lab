package com.tonixlab.karaoke

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Wav {
    fun header(dataLen: Long, ch: Int, rate: Int): ByteArray {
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
}

/** Builds the finished karaoke recording: your vocal with effects over the song, stereo WAV. */
object Mixer {
    fun render(
        vocal: File,
        vFrames: Long,
        song: TrackDecoder.Song?,
        startSong: Int,
        preset: Fx.Preset,
        trackVol: Float,
        vocalVol: Float,
        rate: Int,
        out: File,
        progress: (Float) -> Unit = {}
    ) {
        val fx = Fx(rate, preset)
        val tail = if (preset.reverb > 0f || preset.echo > 0f) rate * 2L else 0L // let the reverb ring out
        val total = vFrames + tail
        RandomAccessFile(vocal, "r").use { vin ->
            RandomAccessFile(out, "rw").use { mo ->
                mo.setLength(0)
                mo.write(Wav.header(total * 4, 2, rate))
                vin.seek(44)
                val chunk = 4096
                val vb = ByteArray(chunk * 2)
                var done = 0L
                while (done < total) {
                    val want = minOf(chunk.toLong(), total - done).toInt()
                    val fromFile = minOf(want.toLong(), maxOf(0L, vFrames - done)).toInt()
                    if (fromFile > 0) vin.readFully(vb, 0, fromFile * 2)
                    val vs = ByteBuffer.wrap(vb).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val ob = ByteBuffer.allocate(want * 4).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until want) {
                        val dry = if (i < fromFile) vs.get(i) / 32768f else 0f
                        val v = fx.process(dry) * vocalVol * 32767f
                        var l = v
                        var r = v
                        val p = startSong + done + i
                        if (song != null && p < song.frames) {
                            l += song.pcm[(p * 2).toInt()] * trackVol
                            r += song.pcm[(p * 2 + 1).toInt()] * trackVol
                        }
                        ob.putShort(clip(l))
                        ob.putShort(clip(r))
                    }
                    mo.write(ob.array())
                    done += want
                    if ((done / chunk) % 64 == 0L) progress(done.toFloat() / total)
                }
            }
        }
    }

    /** Soft limiter: loud peaks are rounded off smoothly instead of cracking. */
    private fun clip(v: Float): Short {
        val knee = 24000f
        val a = kotlin.math.abs(v)
        val out = if (a <= knee) a else knee + (32767f - knee) * kotlin.math.tanh(((a - knee) / (32767f - knee)).toDouble()).toFloat()
        val sgn = if (v < 0f) -out else out
        return sgn.coerceIn(-32768f, 32767f).toInt().toShort()
    }
}
