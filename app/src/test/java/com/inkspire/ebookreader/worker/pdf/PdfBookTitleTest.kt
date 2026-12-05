package com.inkspire.ebookreader.worker.pdf

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfBookTitleTest {
    @Test
    fun `a real metadata title wins`() {
        assertEquals("Moby Dick", PdfBookTitle.choose("  Moby Dick ", "scan_0001.pdf"))
    }

    @Test
    fun `titles a converter made up give way to the file name`() {
        assertEquals("report", PdfBookTitle.choose("Microsoft Word - Document1", "report.pdf"))
        assertEquals("report", PdfBookTitle.choose("draft_v2.docx", "report.pdf"))
        assertEquals("report", PdfBookTitle.choose("Untitled", "report.pdf"))
        assertEquals("report", PdfBookTitle.choose(null, "report.pdf"))
        assertEquals("report", PdfBookTitle.choose(" ", "report.pdf"))
    }
}
