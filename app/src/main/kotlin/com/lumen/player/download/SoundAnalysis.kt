package com.lumen.player.download

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

// what a song sounds like: tempo (beats per minute) and energy (0 calm .. 1 intense), plus the
// measures energy is made from (kept for logs and tuning)
data class Sound(
    val bpm: Float?,
    val energy: Float,
    val loudnessDb: Float,
    val brightnessDb: Float,
    val punch: Float,
    val dynamicsDb: Float,
    val pulse: Float,
)

// collects the decoded samples of one song (interleaved channels, -1..1) in 10 ms frames: the
// whole sound, its low part (bass, kick drums) and its high part (cymbals, voices, distortion)
class SoundMeter(sampleRate: Int, private val channels: Int) {
    private val hop = (sampleRate / FRAME_RATE).coerceAtLeast(1)
    private val lowAlpha = 1 - exp(-2 * PI * 150.0 / sampleRate)
    private var channel = 0
    private var mix = 0.0
    private var low = 0.0
    private var previous = 0.0
    private var sumAll = 0.0
    private var sumLow = 0.0
    private var sumHigh = 0.0
    private var count = 0
    private var size = 0
    private var all = FloatArray(8192)
    private var lows = FloatArray(8192)
    private var highs = FloatArray(8192)

    fun add(sample: Float) {
        mix += sample
        if (++channel < channels) return
        channel = 0
        val x = mix / channels
        mix = 0.0
        low += lowAlpha * (x - low)
        val high = x - previous
        previous = x
        sumAll += x * x
        sumLow += low * low
        sumHigh += high * high
        if (++count == hop) push()
    }

    private fun push() {
        if (size == all.size) {
            all = all.copyOf(size * 2)
            lows = lows.copyOf(size * 2)
            highs = highs.copyOf(size * 2)
        }
        all[size] = (sumAll / count).toFloat()
        lows[size] = (sumLow / count).toFloat()
        highs[size] = (sumHigh / count).toFloat()
        size++
        sumAll = 0.0; sumLow = 0.0; sumHigh = 0.0; count = 0
    }

    // null when the song is too short or silent
    fun result(): Sound? {
        if (size < FRAME_RATE * 10) return null
        val meanAll = (0 until size).sumOf { all[it].toDouble() } / size
        if (meanAll < 1e-9) return null
        val active = (0 until size).filter { all[it] > meanAll * 0.01 }
        if (active.size < FRAME_RATE * 5) return null
        val loudness = 10 * log10(meanAll)
        val brightness = 10 * log10(active.sumOf { highs[it].toDouble() } / active.sumOf { all[it].toDouble() })
        val onsets = onsetEnvelope()
        val punch = active.sumOf { onsets[it].toDouble() } / active.size
        val dynamics = dynamicsDb(meanAll)
        val (bpm, pulse) = tempo(onsets)
        val parts = EnergyParts(loudness, brightness, punch, dynamics, bpm)
        return Sound(bpm, energyOf(parts), loudness.toFloat(), brightness.toFloat(), punch.toFloat(), dynamics.toFloat(), pulse)
    }

    // how much the sound jumps up in each frame (dB), in the low and the high part: drums and
    // strong notes make big jumps, soft pads and strings small ones
    private fun onsetEnvelope(): FloatArray {
        val lowFloor = (0 until size).sumOf { lows[it].toDouble() } / size * 1e-3 + 1e-12
        val highFloor = (0 until size).sumOf { highs[it].toDouble() } / size * 1e-3 + 1e-12
        val lowDb = FloatArray(size) { (10 * log10(lows[it] + lowFloor)).toFloat() }
        val highDb = FloatArray(size) { (10 * log10(highs[it] + highFloor)).toFloat() }
        val result = FloatArray(size)
        for (t in 3 until size) {
            val lowBefore = (lowDb[t - 1] + lowDb[t - 2] + lowDb[t - 3]) / 3
            val highBefore = (highDb[t - 1] + highDb[t - 2] + highDb[t - 3]) / 3
            result[t] = max(0f, lowDb[t] - lowBefore) + max(0f, highDb[t] - highBefore)
        }
        return result
    }

    // the spread between loud and quiet seconds of the song (dB); calm songs vary more
    private fun dynamicsDb(meanAll: Double): Double {
        val blocks = (0 until size / FRAME_RATE).map { b ->
            10 * log10((b * FRAME_RATE until (b + 1) * FRAME_RATE).sumOf { all[it].toDouble() } / FRAME_RATE + 1e-12)
        }.filter { it > 10 * log10(meanAll) - 30 }.sorted()
        if (blocks.size < 5) return 0.0
        return blocks[(blocks.size * 0.9).toInt().coerceAtMost(blocks.size - 1)] - blocks[(blocks.size * 0.1).toInt()]
    }

    // the beat: the time gap at which the jumps repeat best (autocorrelation), preferring tempos
    // near 120 when two are close (a song at 70 also repeats at 140)
    private fun tempo(onsets: FloatArray): Pair<Float?, Float> {
        val start = (size - MAX_FRAMES).coerceAtLeast(0) / 2
        val end = min(size, start + MAX_FRAMES)
        val n = end - start
        val window = FRAME_RATE / 2
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + onsets[start + i]
        val centered = FloatArray(n) { i ->
            val from = max(0, i - window)
            val to = min(n, i + window + 1)
            max(0.0, onsets[start + i] - (prefix[to] - prefix[from]) / (to - from)).toFloat()
        }
        val maxLag = MAX_LAG * 2
        if (n < maxLag * 4) return null to 0f
        val ac = DoubleArray(maxLag + 2)
        for (lag in 0..maxLag + 1) {
            var sum = 0.0
            for (i in 0 until n - lag) sum += centered[i] * centered[i + lag]
            ac[lag] = sum / (n - lag)
        }
        if (ac[0] <= 0) return null to 0f
        var bestLag = -1
        var bestScore = 0.0
        for (lag in MIN_LAG..MAX_LAG) {
            val bpm = 60.0 * FRAME_RATE / lag
            val octaves = ln(bpm / 120.0) / ln(2.0)
            val score = (ac[lag] + 0.5 * ac[2 * lag]) * exp(-0.5 * octaves * octaves / (TEMPO_SPREAD * TEMPO_SPREAD))
            if (score > bestScore) { bestScore = score; bestLag = lag }
        }
        if (bestLag < 0) return null to 0f
        val pulse = (ac[bestLag] / ac[0]).toFloat()
        val left = ac[bestLag - 1]
        val mid = ac[bestLag]
        val right = ac[bestLag + 1]
        val denominator = left - 2 * mid + right
        val shift = if (denominator < 0) (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5) else 0.0
        val bpm = (60.0 * FRAME_RATE / (bestLag + shift)).toFloat()
        return (if (pulse >= MIN_PULSE) bpm else null) to pulse
    }

    companion object {
        const val FRAME_RATE = 100
        private const val MIN_LAG = 25
        private const val MAX_LAG = 110
        private const val MAX_FRAMES = FRAME_RATE * 240
        private const val TEMPO_SPREAD = 1.0
        private const val MIN_PULSE = 0.0f
    }
}

class EnergyParts(val loudnessDb: Double, val brightnessDb: Double, val punch: Double, val dynamicsDb: Double, val bpm: Float?)

// 0..1: loud, bright, punchy, steady and fast songs are energetic; the ranges come from a library
// of real songs (about 5% of songs fall outside each range)
fun energyOf(parts: EnergyParts): Float {
    fun scale(value: Double, low: Double, high: Double) = ((value - low) / (high - low)).coerceIn(0.0, 1.0)
    val loud = scale(parts.loudnessDb, -19.0, -9.0)
    val bright = scale(parts.brightnessDb, -22.0, -10.0)
    val punch = scale(parts.punch, 1.3, 2.9)
    val steady = 1 - scale(parts.dynamicsDb, 2.0, 15.0)
    val fast = parts.bpm?.let { scale(it.toDouble(), 70.0, 170.0) } ?: 0.5
    return (0.3 * loud + 0.2 * bright + 0.25 * punch + 0.15 * steady + 0.1 * fast).toFloat()
}
