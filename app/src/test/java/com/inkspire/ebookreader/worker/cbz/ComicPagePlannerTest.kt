package com.inkspire.ebookreader.worker.cbz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicPagePlannerTest {
    private fun titles(entries: List<String>) = ComicPagePlanner.plan(entries).map { it.title }
    private fun pages(entries: List<String>) = ComicPagePlanner.plan(entries).map { chapter -> chapter.pages.map { it.path } }

    @Test
    fun `unpadded page numbers are in counting order`() {
        assertEquals(
            listOf(listOf("page1.jpg", "page2.jpg", "page10.jpg")),
            pages(listOf("page10.jpg", "page2.jpg", "page1.jpg"))
        )
    }

    @Test
    fun `chapters with the same folder name in different volumes stay apart`() {
        val plan = ComicPagePlanner.plan(
            listOf("Vol 2/Ch 1/01.jpg", "Vol 1/Ch 1/01.jpg", "Vol 1/Ch 1/02.jpg", "Vol 1/Ch 2/01.jpg")
        )
        assertEquals(listOf("Vol 1 / Ch 1", "Vol 1 / Ch 2", "Vol 2 / Ch 1"), plan.map { it.title })
        assertEquals(2, plan[0].pages.size)
    }

    @Test
    fun `chapter folders are in counting order`() {
        assertEquals(
            listOf("Chapter 2", "Chapter 10"),
            titles(listOf("Chapter 10/a.jpg", "Chapter 2/a.jpg"))
        )
    }

    @Test
    fun `the folder every page shares does not name the chapters`() {
        assertEquals(
            listOf("Ch 1", "Ch 2"),
            titles(listOf("My Comic/Ch 1/1.png", "My Comic/Ch 2/1.png"))
        )
    }

    @Test
    fun `pages all in one folder are one untitled chapter`() {
        assertEquals(listOf(null), titles(listOf("My Comic/1.jpg", "My Comic/2.jpg")))
    }

    @Test
    fun `pages at the root come first and untitled`() {
        assertEquals(listOf(null, "Ch 1"), titles(listOf("Ch 1/1.jpg", "cover.jpg")))
    }

    @Test
    fun `mac leftovers, hidden files and non images are not pages`() {
        val plan = ComicPagePlanner.plan(
            listOf("__MACOSX/._1.jpg", "._2.jpg", ".hidden/3.jpg", "ComicInfo.xml", "notes.txt", "1.jpg")
        )
        assertEquals(listOf(listOf("1.jpg")), plan.map { chapter -> chapter.pages.map { it.path } })
    }

    @Test
    fun `encoded names are decoded for titles but read back as listed`() {
        val plan = ComicPagePlanner.plan(listOf("/Ch%201/Page%2B1.JPG", "/Ch%202/1.jpg"))
        assertEquals(listOf("Ch 1", "Ch 2"), plan.map { it.title })
        assertEquals("/Ch%201/Page%2B1.JPG", plan[0].pages[0].entry)
        assertEquals("Ch 1/Page+1.JPG", plan[0].pages[0].path)
    }

    @Test
    fun `an archive with no images plans nothing`() {
        assertTrue(ComicPagePlanner.plan(listOf("ComicInfo.xml")).isEmpty())
    }

    @Test
    fun `natural order compares long digit runs without overflow`() {
        assertTrue(NaturalOrder.compareNames("a99999999999999999999", "a100000000000000000000") < 0)
        assertTrue(NaturalOrder.compareNames("a2", "A10") < 0)
    }
}
