package com.inkspire.ebookreader.tts.vieneu.turbo

import org.junit.Assert.assertEquals
import org.junit.Test

/** Expected values are what `vieneu_utils.core_utils` (vieneu 3.8.6) gives for the same phonemes. */
class VieNeuTurboSynthesizerTest {
    @Test
    fun `syllables are counted per Vietnamese word and per English vowel group`() {
        assertEquals(2, VieNeuTurboSynthesizer.syllableCount("sˈin tʃˈaː2w."))
        assertEquals(1, VieNeuTurboSynthesizer.syllableCount("kˌuə4"))
        assertEquals(2, VieNeuTurboSynthesizer.syllableCount("ɹˈiːdɚ"))
        assertEquals(
            13, VieNeuTurboSynthesizer.syllableCount("sˈin tʃˈaː2w, ɗˈəɪ lˌaː2 zˈɔ6ŋ ɗˈɔ6k tˈy4 ŋˈiɛ6m kˌuə4 ˈɪŋk spˈaɪɚ ɹˈiːdɚ.")
        )
    }

    @Test
    fun `a short chunk is capped by its syllables and a long one by its length`() {
        assertEquals(13, VieNeuTurboSynthesizer.maxExpectedFrames("kˌuə4"))
        assertEquals(18, VieNeuTurboSynthesizer.maxExpectedFrames("ɗˈəɪ lˌaː2"))
        assertEquals(23, VieNeuTurboSynthesizer.maxExpectedFrames("<en>ɹˈiːdɚ</en> tˈy4"))
        assertEquals(
            172, VieNeuTurboSynthesizer.maxExpectedFrames("sˈin tʃˈaː2w, ɗˈəɪ lˌaː2 zˈɔ6ŋ ɗˈɔ6k tˈy4 ŋˈiɛ6m kˌuə4 ˈɪŋk spˈaɪɚ ɹˈiːdɚ.")
        )
    }
}
