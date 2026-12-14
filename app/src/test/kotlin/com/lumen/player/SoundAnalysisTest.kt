package com.lumen.player

import com.lumen.player.download.SoundMeter
import com.lumen.player.playback.smart.SmartModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class SoundAnalysisTest {
    private val rate = 44100

    // a drum-like hit (noise that fades fast) on every beat, over a soft tone
    private fun beat(bpm: Double, seconds: Int, loud: Float): SoundMeter {
        val meter = SoundMeter(rate, 2)
        val random = Random(1)
        val period = (rate * 60 / bpm).toInt()
        for (i in 0 until rate * seconds) {
            val sinceHit = i % period
            val hit = if (sinceHit < rate / 10) (random.nextFloat() * 2 - 1) * exp(-sinceHit / (rate * 0.02)).toFloat() else 0f
            val tone = 0.1f * sin(2 * PI * 220 * i / rate).toFloat()
            val v = (hit * loud + tone).coerceIn(-1f, 1f)
            meter.add(v); meter.add(v)
        }
        return meter
    }

    private fun calm(seconds: Int): SoundMeter {
        val meter = SoundMeter(rate, 2)
        for (i in 0 until rate * seconds) {
            val swell = 0.5f + 0.5f * sin(2 * PI * i / (rate * 8.0)).toFloat()
            val v = 0.05f * swell * sin(2 * PI * 196 * i / rate).toFloat()
            meter.add(v); meter.add(v)
        }
        return meter
    }

    @Test
    fun findsTheTempo() {
        val sound = beat(120.0, 40, 0.9f).result()
        assertNotNull(sound)
        assertEquals(120.0, sound!!.bpm!!.toDouble(), 2.0)
        assertEquals(95.0, beat(95.0, 40, 0.9f).result()!!.bpm!!.toDouble(), 2.0)
    }

    @Test
    fun loudBeatIsMoreEnergeticThanCalmTone() {
        val loud = beat(128.0, 40, 1f).result()!!
        val soft = calm(40).result()!!
        assertTrue("${loud.energy} > ${soft.energy}", loud.energy > soft.energy + 0.3f)
    }

    @Test
    fun tooShortOrSilentGivesNothing() {
        assertEquals(null, beat(120.0, 5, 0.9f).result())
        val silent = SoundMeter(rate, 1)
        repeat(rate * 20) { silent.add(0f) }
        assertEquals(null, silent.result())
    }

    @Test
    fun doubleTempoIsClose() {
        assertEquals(0.0, SmartModel.tempoGap(85f, 170f), 0.001)
        assertEquals(5.0, SmartModel.tempoGap(90f, 85f), 0.001)
        assertEquals(40.0, SmartModel.tempoGap(80f, 120f), 0.001)
    }
}
