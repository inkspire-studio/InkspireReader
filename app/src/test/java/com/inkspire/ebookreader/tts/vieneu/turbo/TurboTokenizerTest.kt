package com.inkspire.ebookreader.tts.vieneu.turbo

import org.junit.Assert.assertEquals
import org.junit.Test

class TurboTokenizerTest {
    private val tokenizer = TurboTokenizer(javaClass.getResource("/vieneu/turbo_tokenizer.json")!!.readText())

    @Test
    fun `phonemes of Vietnamese and English words encode as Hugging Face tokenizers does`() {
        val phonemes = "sˈin tʃˈaː2w, ɗˈəɪ lˌaː2 zˈɔ6ŋ ɗˈɔ6k tˈy4 ŋˈiɛ6m kˌuə4 ˈɪŋk spˈaɪɚ ɹˈiːdɚ."
        // What `tokenizers` gives for the same text with the model's tokenizer.json.
        val expected = listOf(
            159, 325, 149, 154, 358, 319, 325, 141, 327, 94, 163, 88, 76, 307, 325, 308, 314, 351, 326, 141, 327, 94, 364, 325,
            306, 98, 303, 76, 307, 325, 306, 98, 151, 358, 325, 165, 96, 76, 303, 325, 149, 310, 98, 153, 350, 326, 161, 308, 96,
            76, 325, 314, 303, 151, 357, 156, 325, 141, 314, 309, 76, 317, 325, 149, 327, 144, 309, 90,
        )
        assertEquals(expected, tokenizer.encode(phonemes).toList())
    }
}
