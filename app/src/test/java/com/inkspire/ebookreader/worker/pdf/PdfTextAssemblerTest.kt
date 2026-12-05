package com.inkspire.ebookreader.worker.pdf

import com.inkspire.ebookreader.util.StoredText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfTextAssemblerTest {
    private fun text(value: String) = PdfBlock.Text(value)
    private fun image(path: String) = PdfBlock.Image(path)

    @Test
    fun `lines join with spaces and hyphenated words join again`() {
        assertEquals(
            "An example of hyphenation",
            PdfTextAssembler.paragraph(listOf("An exam-", "ple of hyphen-", "ation"))
        )
        assertEquals("the Anglo-Saxon kings", PdfTextAssembler.paragraph(listOf("the Anglo-", "Saxon kings")))
        assertEquals("pages 10 - 12", PdfTextAssembler.paragraph(listOf("pages 10 -", "12")))
    }

    @Test
    fun `whitespace collapses and blank lines vanish`() {
        assertEquals("a b c", PdfTextAssembler.paragraph(listOf("  a \t b ", "", "c  ")))
    }

    @Test
    fun `a paragraph that is only a page number is dropped`() {
        assertNull(PdfTextAssembler.paragraph(listOf("42")))
        assertNull(PdfTextAssembler.paragraph(listOf("   ")))
        assertEquals("Chapter 7", PdfTextAssembler.paragraph(listOf("Chapter", "7")))
    }

    @Test
    fun `images go ahead of the first paragraph below them`() {
        val blocks = PdfTextAssembler.interleave(
            paragraphs = listOf(PlacedBlock(100f, text("first")), PlacedBlock(500f, text("second"))),
            images = listOf(PlacedBlock(800f, image("bottom")), PlacedBlock(300f, image("middle")), PlacedBlock(10f, image("top")))
        )
        assertEquals(listOf(image("top"), text("first"), image("middle"), text("second"), image("bottom")), blocks)
    }

    @Test
    fun `paragraph order is kept even when position disagrees`() {
        val blocks = PdfTextAssembler.interleave(
            paragraphs = listOf(PlacedBlock(500f, text("left column")), PlacedBlock(100f, text("right column"))),
            images = emptyList()
        )
        assertEquals(listOf(text("left column"), text("right column")), blocks)
    }

    @Test
    fun `a paragraph cut by a page break is one paragraph`() {
        assertEquals(
            listOf("It went on and on until the end.", "Next."),
            PdfTextAssembler.finish(listOf(listOf(text("It went on and")), listOf(text("on until the end."), text("Next."))))
        )
    }

    @Test
    fun `finished sentences and images stop the join`() {
        assertEquals(
            listOf("Done.", "lowercase start"),
            PdfTextAssembler.finish(listOf(listOf(text("Done.")), listOf(text("lowercase start"))))
        )
        assertEquals(
            listOf("no end", "p.png", "but more"),
            PdfTextAssembler.finish(listOf(listOf(text("no end"), image("p.png")), listOf(text("but more"))))
        )
    }

    @Test
    fun `a less-than sign is stored as the marker`() {
        assertEquals(listOf(StoredText.encode("if a <b> c")), PdfTextAssembler.finish(listOf(listOf(text("if a <b> c")))))
    }
}
