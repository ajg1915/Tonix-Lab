package com.tonixlab.karaoke

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Voice effects for karaoke: clean-up (low cut + gentle compressor), echo and reverb.
 * Mono in, mono out, samples in -1..1. One instance per audio path (live monitor or mixdown).
 */
class Fx(private val rate: Int, val preset: Preset) {

    data class Preset(
        val name: String,
        val reverb: Float = 0f,   // wet level
        val room: Float = 0.6f,   // 0..1 room size
        val damp: Float = 0.5f,   // 0..1 high-frequency damping in the reverb
        val echoMs: Int = 0,
        val echoFb: Float = 0f,
        val echo: Float = 0f,     // wet level
        val warmHz: Float = 0f,   // gentle high cut, 0 = off
        val clean: Boolean = true // low cut + compressor
    )

    companion object {
        val PRESETS = listOf(
            Preset("Dry", clean = false),
            Preset("Studio", reverb = 0.18f, room = 0.55f, damp = 0.5f),
            Preset("Hall", reverb = 0.32f, room = 0.86f, damp = 0.35f),
            Preset("Echo", reverb = 0.12f, room = 0.6f, echoMs = 320, echoFb = 0.35f, echo = 0.28f),
            Preset("Old Soul", reverb = 0.22f, room = 0.7f, damp = 0.6f, echoMs = 110, echo = 0.18f, warmHz = 7000f),
            Preset("Stadium", reverb = 0.36f, room = 0.93f, damp = 0.3f, echoMs = 420, echoFb = 0.3f, echo = 0.2f)
        )

        fun byName(n: String?): Preset = PRESETS.firstOrNull { it.name == n } ?: PRESETS[1]
    }

    // ---- reverb (Freeverb style) ----
    private class Comb(size: Int) {
        val buf = FloatArray(size); var i = 0; var store = 0f
        fun run(x: Float, fb: Float, damp: Float): Float {
            val o = buf[i]
            store = o * (1 - damp) + store * damp
            buf[i] = x + store * fb
            if (++i >= buf.size) i = 0
            return o
        }
    }

    private class AllPass(size: Int) {
        val buf = FloatArray(size); var i = 0
        fun run(x: Float): Float {
            val b = buf[i]
            buf[i] = x + b * 0.5f
            if (++i >= buf.size) i = 0
            return b - x
        }
    }

    private val sc = rate / 44100f
    private val combs = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617).map { Comb((it * sc).toInt().coerceAtLeast(1)) }
    private val aps = intArrayOf(556, 441, 341, 225).map { AllPass((it * sc).toInt().coerceAtLeast(1)) }
    private val fb = 0.7f + preset.room * 0.28f
    private val damp = preset.damp * 0.4f

    // ---- echo ----
    private val echoBuf = FloatArray(((preset.echoMs.coerceAtLeast(1)) * rate / 1000).coerceAtLeast(1))
    private var echoI = 0

    // ---- low cut (one-pole high-pass ~90 Hz) and warm high cut ----
    private val hpA = exp(-2.0 * Math.PI * 90.0 / rate).toFloat()
    private var hpX = 0f
    private var hpY = 0f
    private val lpA = if (preset.warmHz > 0f) exp(-2.0 * Math.PI * preset.warmHz / rate).toFloat() else 0f
    private var lpY = 0f

    // ---- compressor: -18 dB threshold, 3:1, fast attack, medium release, +4 dB makeup ----
    private var env = 0f
    private val atk = exp(-1.0 / (0.005 * rate)).toFloat()
    private val rel = exp(-1.0 / (0.15 * rate)).toFloat()
    private val makeup = 10f.pow(4f / 20f)

    fun process(input: Float): Float {
        var x = input
        if (preset.clean) {
            val y = hpA * (hpY + x - hpX)
            hpX = x
            hpY = y
            x = y
            val a = abs(x)
            env = if (a > env) atk * env + (1 - atk) * a else rel * env + (1 - rel) * a
            if (env > 1e-6f) {
                val db = 20f * log10(env)
                if (db > -18f) {
                    val over = db - (-18f)
                    val gr = over - over / 3f
                    x *= 10f.pow(-gr / 20f)
                }
            }
            x *= makeup
        }
        if (lpA > 0f) {
            lpY = (1 - lpA) * x + lpA * lpY
            x = lpY
        }
        var out = x
        if (preset.echo > 0f) {
            val d = echoBuf[echoI]
            echoBuf[echoI] = x + d * preset.echoFb
            if (++echoI >= echoBuf.size) echoI = 0
            out += d * preset.echo
        }
        if (preset.reverb > 0f) {
            val inp = x * 0.015f
            var r = 0f
            for (c in combs) r += c.run(inp, fb, damp)
            for (a in aps) r = a.run(r)
            out += r * preset.reverb * 3f
        }
        return out
    }
}
