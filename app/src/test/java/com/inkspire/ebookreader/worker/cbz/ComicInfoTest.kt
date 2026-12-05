package com.inkspire.ebookreader.worker.cbz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComicInfoTest {
    private fun parse(body: String) = ComicInfo.parse(
        """<?xml version="1.0" encoding="utf-8"?>
        <ComicInfo xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">$body</ComicInfo>""".toByteArray()
    )

    @Test
    fun `issues of one series get different titles`() {
        assertEquals("Saga #1", parse("<Series>Saga</Series><Number>1</Number>")?.title)
        assertEquals("Saga #2", parse("<Series>Saga</Series><Number>2</Number>")?.title)
    }

    @Test
    fun `the issue title follows the series and number`() {
        assertEquals(
            "Saga #1: Chapter One",
            parse("<Series>Saga</Series><Number>1</Number><Title>Chapter One</Title>")?.title
        )
    }

    @Test
    fun `the volume stands in for a missing number`() {
        assertEquals("Saga #3", parse("<Series>Saga</Series><Volume>3</Volume>")?.title)
    }

    @Test
    fun `a title alone is the title, and blank fields are absent`() {
        val info = parse("<Title>One Shot</Title><Series>  </Series><Summary></Summary>")
        assertEquals("One Shot", info?.title)
        assertNull(info?.summary)
    }

    @Test
    fun `nothing to name the book with gives no title`() {
        assertNull(parse("<Writer>Someone</Writer>")?.title)
    }

    @Test
    fun `writers are split and trimmed`() {
        assertEquals(listOf("A. Writer", "B. Writer"), parse("<Writer>A. Writer , B. Writer;</Writer>")?.writers)
    }

    @Test
    fun `a file that is not comic info is ignored`() {
        assertNull(ComicInfo.parse("<html><body/></html>".toByteArray()))
        assertNull(ComicInfo.parse(byteArrayOf(0, 1, 2)))
    }
}
