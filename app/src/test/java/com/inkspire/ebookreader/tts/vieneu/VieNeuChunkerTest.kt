package com.inkspire.ebookreader.tts.vieneu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VieNeuChunkerTest {
    /** Stands in for sea-g2p: normalization writes "3" out as a long word, and the end rule adds a missing ".". */
    private val chunker = VieNeuChunker(
        normalize = { it.replace("3", "ba mươi ba nghìn") },
        puncNorm = { if (it.trimEnd().last() in ".!?,") it else "$it." },
    )

    @Test
    fun `short sentences share a chunk and the paragraph end gets the long pause`() {
        val text = "Đêm đó, trời mưa rất to. Lan ngồi bên cửa sổ. Cô lật từng trang thật chậm."
        val chunks = chunker.chunk(text)
        assertEquals(1, chunks.size)
        assertEquals(0, chunks[0].start)
        assertEquals(text.length, chunks[0].end)
        assertEquals(0.70f, chunks[0].pauseSeconds)
    }

    @Test
    fun `chunks stay within the limit and cover the paragraph in order`() {
        val sentence = "Bỗng có tiếng gõ cửa vang lên trong đêm khuya tĩnh mịch, khiến cô giật mình đánh rơi cuốn sách. "
        val text = sentence.repeat(5).trim()
        val chunks = chunker.chunk(text)
        assertTrue(chunks.size > 1)
        chunks.forEach { assertTrue(it.text, it.text.length <= 140 + 15) }
        chunks.zipWithNext().forEach { (a, b) -> assertTrue(a.end <= b.start) }
        assertEquals(0, chunks.first().start)
        assertEquals(text.length, chunks.last().end)
        chunks.dropLast(1).forEach { assertEquals(0.50f, it.pauseSeconds) }
    }

    @Test
    fun `a long sentence is cut after commas and a cut inside a sentence gets the short pause`() {
        val part = "một đoạn văn khá dài để kiểm tra việc cắt câu theo dấu phẩy"
        val text = List(4) { part }.joinToString(", ") + "."
        val chunks = chunker.chunk(text)
        assertTrue(chunks.size > 1)
        assertEquals(0.30f, chunks.first().pauseSeconds)
        assertTrue(chunks.first().text.endsWith(","))
    }

    @Test
    fun `length is measured after normalization`() {
        val text = "Giá là 3 3 3 3 3 đồng. " + "Giá là 3 3 3 3 3 đồng."
        assertEquals(2, chunker.chunk(text).size)
    }

    @Test
    fun `a short chunk is merged into its neighbour`() {
        val long = "Bỗng có tiếng gõ cửa vang lên trong đêm khuya tĩnh mịch khiến cô giật mình đánh rơi cuốn sách xuống sàn nhà"
        val text = "$long, $long. Ừ."
        val chunks = chunker.chunk(text)
        assertTrue(chunks.none { it.text.length < 20 })
        assertEquals(text.length, chunks.last().end)
    }

    @Test
    fun `reading resumes from an offset at the sentence that holds it`() {
        val text = "Câu thứ nhất khá là dài ở đây. Câu thứ hai cũng khá là dài ở đây."
        val from = text.indexOf("Câu thứ hai")
        val chunks = chunker.chunk(text, from)
        assertEquals(from, chunks.first().start)
    }

    @Test
    fun `a blank or image paragraph has nothing to say`() {
        assertEquals(emptyList<VieNeuChunk>(), chunker.chunk(" "))
    }
}
