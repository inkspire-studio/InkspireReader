package com.inkspire.ebookreader.tts.vieneu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VieNeuAudioTest {
    private val rate = 24_000

    /** [lead] s of silence, [voiced] s of a loud tone, [tail] s of silence. */
    private fun clip(lead: Double, voiced: Double, tail: Double): FloatArray {
        val a = (lead * rate).toInt()
        val b = (voiced * rate).toInt()
        val c = (tail * rate).toInt()
        return FloatArray(a + b + c) { i -> if (i in a until a + b) (if (i % 2 == 0) 0.5f else -0.5f) else 0f }
    }

    @Test
    fun `edge silence is measured in 10 ms windows`() {
        val (lead, tail) = VieNeuAudio.edgeSilence(clip(0.3, 1.0, 0.2), rate)
        assertEquals(7200, lead)
        assertEquals(4800, tail)
    }

    @Test
    fun `trimming keeps 40 ms of silence at each end and fades the edges`() {
        val out = VieNeuAudio.trimAndFade(clip(0.3, 1.0, 0.2), rate)
        assertEquals(24_000 + 2 * 960, out.size)
        assertEquals(0f, out.first())
        assertEquals(0f, out.last())
    }

    @Test
    fun `the pause added counts the silence already at both edges`() {
        val previous = clip(0.0, 0.5, 0.1)
        val next = clip(0.1, 0.5, 0.0)
        assertEquals((0.5 * rate).toInt() - 2400 - 2400, VieNeuAudio.pauseSamples(previous, next, rate, 0.5f))
        assertEquals(0, VieNeuAudio.pauseSamples(previous, next, rate, 0.1f))
    }

    @Test
    fun `all silence counts as one long edge`() {
        val silent = FloatArray(rate)
        val (lead, tail) = VieNeuAudio.edgeSilence(silent, rate)
        assertEquals(rate, lead)
        assertEquals(0, tail)
        assertTrue(VieNeuAudio.trimAndFade(silent, rate).size <= 960)
    }
}
