package com.inkspire.ebookreader.tts.vieneu

import java.text.BreakIterator
import java.util.Locale

/**
 * One piece of a paragraph that VieNeu-TTS speaks in a single pass.
 *
 * @property text the normalized text with VieNeu's end-of-chunk punctuation applied, ready to phonemize.
 * @property start where the piece begins in the paragraph as stored, in UTF-16 chars, for highlighting.
 * @property end where it ends there, exclusive.
 * @property pauseSeconds the silence that follows it: longest at the end of the paragraph, shortest inside a sentence.
 */
data class VieNeuChunk(val text: String, val start: Int, val end: Int, val pauseSeconds: Float)

/**
 * Splits a paragraph into the chunks VieNeu-TTS reads, following the rules of its own Python pipeline. The model was trained
 * on clips of at most 15 s, so a chunk holds whole sentences up to [maxChars] characters of normalized text; a longer
 * sentence is cut at commas, then between words. A chunk shorter than [minChars] is merged into a neighbour, because one
 * standing alone comes out garbled.
 *
 * Sentences are split on the paragraph as stored and normalized one by one, so a "?" inside a quotation does not end a
 * sentence, and lengths are measured after normalization, when "3,5 triệu" has become words.
 *
 * @param normalize sea-g2p normalization without the end-of-chunk rule.
 * @param puncNorm sea-g2p's end-of-chunk rule.
 */
class VieNeuChunker(
    private val normalize: (String) -> String,
    private val puncNorm: (String) -> String,
    private val maxChars: Int = 140,
    private val minChars: Int = 20,
) {
    private data class Piece(val text: String, val start: Int, val end: Int)

    /** The chunks of [paragraph], in reading order, starting at [fromOffset]. Empty when nothing there is speakable. */
    fun chunk(paragraph: String, fromOffset: Int = 0): List<VieNeuChunk> {
        val pieces = sentences(paragraph, fromOffset.coerceIn(0, paragraph.length)).flatMap { splitLong(paragraph, it) }
        val packed = pack(pieces)
        val chunks = packed.mapIndexed { i, chunk ->
            val text = puncNorm(chunk.text)
            val pause = when {
                i == packed.lastIndex -> PARAGRAPH_PAUSE
                text.trimEnd().lastOrNull() in SENTENCE_END -> SENTENCE_PAUSE
                else -> MINOR_PAUSE
            }
            VieNeuChunk(text, chunk.start, chunk.end, pause)
        }
        return mergeShort(chunks.toMutableList())
    }

    /** The paragraph's sentences from [from], each normalized, with their place in the paragraph. */
    private fun sentences(paragraph: String, from: Int): List<Piece> {
        val iterator = BreakIterator.getSentenceInstance(VIETNAMESE)
        iterator.setText(paragraph)
        val out = mutableListOf<Piece>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end > from) piece(paragraph, maxOf(start, from), end)?.let { out += it }
            start = end
            end = iterator.next()
        }
        return out
    }

    /** [paragraph] between [start] and [end] with surrounding blanks dropped, normalized; null when nothing is left. */
    private fun piece(paragraph: String, start: Int, end: Int): Piece? {
        var s = start
        var e = end
        while (s < e && paragraph[s].isWhitespace()) s++
        while (e > s && paragraph[e - 1].isWhitespace()) e--
        if (s == e) return null
        val text = normalize(paragraph.substring(s, e)).trim()
        return if (text.isEmpty()) null else Piece(text, s, e)
    }

    /** [sentence] as is when it fits, otherwise cut after `, ; : - – —`, and a part still too long cut between words. */
    private fun splitLong(paragraph: String, sentence: Piece): List<Piece> {
        if (sentence.text.length <= maxChars) return listOf(sentence)
        val parts = mutableListOf<Piece>()
        var partStart = sentence.start
        MINOR_BREAK.findAll(paragraph.substring(sentence.start, sentence.end)).forEach { match ->
            val cut = sentence.start + match.range.first
            piece(paragraph, partStart, cut)?.let { parts += it }
            partStart = sentence.start + match.range.last + 1
        }
        piece(paragraph, partStart, sentence.end)?.let { parts += it }
        return parts.flatMap { if (it.text.length <= maxChars) listOf(it) else splitWords(paragraph, it) }
    }

    /** [part] cut between words into pieces whose stored text fits [maxChars]; normalized text may run a little longer. */
    private fun splitWords(paragraph: String, part: Piece): List<Piece> {
        val out = mutableListOf<Piece>()
        var pieceStart = part.start
        var lastSpace = -1
        var i = part.start
        while (i < part.end) {
            if (paragraph[i].isWhitespace()) lastSpace = i
            if (i - pieceStart >= maxChars && lastSpace > pieceStart) {
                piece(paragraph, pieceStart, lastSpace)?.let { out += it }
                pieceStart = lastSpace + 1
            }
            i++
        }
        piece(paragraph, pieceStart, part.end)?.let { out += it }
        return out
    }

    /**
     * Joins pieces greedily, in order, while the chunk stays within [maxChars]. A piece short enough to fit in the slack still
     * joins the chunk before it, so a stray "phương." does not stand alone.
     */
    private fun pack(pieces: List<Piece>): List<Piece> {
        val out = mutableListOf<Piece>()
        var current: Piece? = null
        for (piece in pieces) {
            current = when {
                current == null -> piece
                fits(current.text.length, piece.text.length) -> Piece("${current.text} ${piece.text}", current.start, piece.end)
                else -> {
                    out += current
                    piece
                }
            }
        }
        current?.let { out += it }
        return out
    }

    private fun fits(currentLength: Int, addedLength: Int): Boolean {
        val total = currentLength + 1 + addedLength
        val slack = minOf(TAIL_SLACK, maxChars / 8)
        return total <= maxChars || (addedLength <= slack && total <= maxChars + slack)
    }

    /** Merges each chunk shorter than [minChars] into its shorter neighbour (the next one on a tie), shortest first. */
    private fun mergeShort(chunks: MutableList<VieNeuChunk>): List<VieNeuChunk> {
        while (chunks.size > 1) {
            val i = chunks.indices.filter { chunks[it].text.trim().length < minChars }
                .minByOrNull { chunks[it].text.trim().length } ?: break
            val mergeRight = i == 0 || (i < chunks.lastIndex && chunks[i + 1].text.length <= chunks[i - 1].text.length)
            val (left, right) = if (mergeRight) i to i + 1 else i - 1 to i
            val a = chunks[left]
            val b = chunks[right]
            chunks[left] = VieNeuChunk("${a.text} ${b.text}", a.start, b.end, b.pauseSeconds)
            chunks.removeAt(right)
        }
        return chunks
    }

    private companion object {
        val VIETNAMESE: Locale = Locale.forLanguageTag("vi")
        val MINOR_BREAK = Regex("(?<=[,;:\\-–—])\\s+")
        val SENTENCE_END = setOf('.', '!', '?')
        const val TAIL_SLACK = 15
        const val PARAGRAPH_PAUSE = 0.70f
        const val SENTENCE_PAUSE = 0.50f
        const val MINOR_PAUSE = 0.30f
    }
}
