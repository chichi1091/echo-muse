package jp.nuits.echomuse.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/**
 * Drop-in replacement for jp.nuits.muse.rtc.Pcm16To24 from muse-gadget-android (MIT, Copyright (c)
 * 2026 Atsushi Nakamura, same terms as this repository's LICENSE), based on its design and producing
 * byte-identical output. The SDK version computes a Long modulo for every
 * filter tap; on 32-bit devices that is a software routine and used ~40% of a core while idle.
 * Here taps are pre-split by output phase and the inner loop uses only Int indices and doubles.
 */
class FastPcm16To24 {
    private companion object {
        const val HALF = 144
        const val HISTORY = 96

        // Same prototype filter as the SDK (same expressions, same summation order).
        val TAPS: DoubleArray = run {
            val count = 2 * HALF + 1
            val fc = 7_720.0 / 48_000.0
            val raw = DoubleArray(count) { i ->
                val m = (i - HALF).toDouble()
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.5 - 0.5 * cos(2 * PI * i / (count - 1))
                sinc * w
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[i] * 3.0 / sum }
        }

        // PHASE[r] holds the taps for output n with n mod 3 == r, in increasing input order.
        val PHASE: Array<DoubleArray> = arrayOf(
            DoubleArray(97) { TAPS[3 * it] },
            DoubleArray(96) { TAPS[1 + 3 * it] },
            DoubleArray(96) { TAPS[2 + 3 * it] },
        )
    }

    private var buf = DoubleArray(HISTORY + 1024)
    private var filled = HISTORY // HISTORY leading zeros stand for input before the start
    private var last = HISTORY // buffer index of the newest input the next output needs
    private var phase = 0
    private var scratch = ByteArray(0)

    fun feed(pcm16kLe: ByteArray): ByteArray {
        require(pcm16kLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val count = pcm16kLe.size / 2
        if (count == 0) return ByteArray(0)
        if (buf.size < filled + count) buf = buf.copyOf(filled + count)
        val maxOut = count * 3 / 2 + 2
        if (scratch.size < maxOut * 2) scratch = ByteArray(maxOut * 2)
        val b = buf
        var f = filled
        var s = 0
        for (i in 0 until count) {
            b[f++] = ((pcm16kLe[s].toInt() and 0xFF) or (pcm16kLe[s + 1].toInt() shl 8)).toShort().toDouble()
            s += 2
        }
        var l = last
        var r = phase
        var o = 0
        val out = scratch
        while (l < f) {
            val taps = PHASE[r]
            val n = taps.size
            var at = l - n + 1
            var acc = 0.0
            for (k in 0 until n) acc += taps[k] * b[at++]
            // kotlin.math.round (half to even), exactly as the SDK does.
            val v = round(acc).toInt().coerceIn(-32768, 32767)
            out[o++] = v.toByte()
            out[o++] = (v shr 8).toByte()
            if (r == 2) { r = 0; l++ } else { if (r == 1) l++; r++ }
        }
        // Keep only the newest HISTORY samples the next output can still reach.
        val drop = l - HISTORY
        System.arraycopy(b, drop, b, 0, f - drop)
        filled = f - drop
        last = HISTORY
        phase = r
        return out.copyOf(o)
    }
}
