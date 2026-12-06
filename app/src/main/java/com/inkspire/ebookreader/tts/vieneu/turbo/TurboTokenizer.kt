package com.inkspire.ebookreader.tts.vieneu.turbo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.Normalizer
import java.util.regex.Pattern

/**
 * The phoneme tokenizer of VieNeu-TTS v3 Turbo: a byte-level BPE read from the model's `tokenizer.json`, reproducing what
 * Hugging Face `tokenizers` does with that file (added tokens split out first, NFC, the GPT-2 split pattern, byte-level
 * alphabet, merges by rank). The model reads token ids, so a tokenizer that splits differently mispronounces.
 *
 * Only the parts this file uses are implemented: no dropout, no byte fallback, no subword prefix or suffix.
 */
class TurboTokenizer(json: String) {
    private val vocab: Map<String, Int>
    private val ranks: Map<String, Int>
    private val added: Map<String, Int>
    private val addedPattern: Pattern?
    private val unk: Int

    init {
        val root = Json.parseToJsonElement(json).jsonObject
        val model = root.getValue("model").jsonObject
        vocab = model.getValue("vocab").jsonObject.mapValues { it.value.jsonPrimitive.int }
        val merges = model.getValue("merges").jsonArray
        ranks = HashMap<String, Int>(merges.size * 2).apply {
            merges.forEachIndexed { i, pair ->
                val key = if (pair is JsonArray) pair[0].jsonPrimitive.content + SEP + pair[1].jsonPrimitive.content
                else pair.jsonPrimitive.content.replaceFirst(' ', SEP)
                put(key, i)
            }
        }
        added = root["added_tokens"]?.jsonArray.orEmpty().associate { token ->
            token.jsonObject.getValue("content").jsonPrimitive.content to token.jsonObject.getValue("id").jsonPrimitive.int
        }
        addedPattern = if (added.isEmpty()) null
        else Pattern.compile(added.keys.sortedByDescending { it.length }.joinToString("|") { Pattern.quote(it) })
        unk = model["unk_token"]?.jsonPrimitive?.content?.let { vocab[it] ?: added[it] } ?: 0
    }

    /** Token ids of [text], without BOS or EOS. */
    fun encode(text: String): IntArray {
        val out = ArrayList<Int>(text.length)
        var last = 0
        val matcher = addedPattern?.matcher(text)
        while (matcher != null && matcher.find()) {
            encodePlain(text.substring(last, matcher.start()), out)
            out += added.getValue(matcher.group())
            last = matcher.end()
        }
        encodePlain(text.substring(last), out)
        return out.toIntArray()
    }

    private fun encodePlain(text: String, out: MutableList<Int>) {
        if (text.isEmpty()) return
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        val matcher = SPLIT.matcher(normalized)
        while (matcher.find()) {
            val word = buildString { for (b in matcher.group().toByteArray(Charsets.UTF_8)) append(BYTE_CHARS[b.toInt() and 0xFF]) }
            for (symbol in merge(word)) out += vocab[symbol] ?: unk
        }
    }

    /** The BPE of one pre-tokenized [word]: repeatedly joins the adjacent pair with the lowest merge rank. */
    private fun merge(word: String): List<String> {
        val symbols = word.map { it.toString() }.toMutableList()
        while (symbols.size > 1) {
            var best = -1
            var bestRank = Int.MAX_VALUE
            for (i in 0 until symbols.size - 1) {
                val rank = ranks[symbols[i] + SEP + symbols[i + 1]] ?: continue
                if (rank < bestRank) {
                    bestRank = rank
                    best = i
                }
            }
            if (best < 0) break
            val left = symbols[best]
            val right = symbols[best + 1]
            var i = 0
            while (i < symbols.size - 1) {
                if (symbols[i] == left && symbols[i + 1] == right) {
                    symbols[i] = left + right
                    symbols.removeAt(i + 1)
                }
                i++
            }
        }
        return symbols
    }

    private companion object {
        const val SEP = '\u0000'

        /**
         * The split pattern from the model's `tokenizer.json`. Android's regex is ICU, where `\s` is already Unicode whitespace
         * as in Rust; it rejects `UNICODE_CHARACTER_CLASS`.
         */
        val SPLIT: Pattern = Pattern.compile(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+"
        )

        /** GPT-2's byte-to-character table: printable bytes stand for themselves, the rest move above U+0100. */
        val BYTE_CHARS: CharArray = CharArray(256).also { table ->
            val printable = (33..126) + (161..172) + (174..255)
            var next = 256
            for (b in 0 until 256) table[b] = if (b in printable) b.toChar() else (next++).toChar()
        }
    }
}
