package com.inkspire.ebookreader.worker.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfChapterPlannerTest {
    private fun entry(title: String?, page: Int, depth: Int = 0) = PdfOutlineEntry(title, page, depth)

    @Test
    fun `pages ahead of the first bookmark are kept as their own chapter`() {
        val plan = PdfChapterPlanner.plan(10, listOf(entry("One", 3), entry("Two", 6)))
        assertEquals(
            listOf(PdfChapterPlan(null, 0, 2), PdfChapterPlan("One", 3, 5), PdfChapterPlan("Two", 6, 9)),
            plan
        )
    }

    @Test
    fun `bookmarks on the same page make one chapter named by the first`() {
        val plan = PdfChapterPlanner.plan(5, listOf(entry("Part I", 0), entry("Chapter 1", 0, 1), entry("Chapter 2", 2, 1)))
        assertEquals(listOf(PdfChapterPlan("Part I", 0, 1), PdfChapterPlan("Chapter 2", 2, 4)), plan)
    }

    @Test
    fun `every page lands in exactly one chapter`() {
        val plan = PdfChapterPlanner.plan(
            40,
            listOf(entry("B", 20), entry("A", 5), entry("A.1", 7, 1), entry("A.1.a", 8, 2), entry("Bad", 99))
        )
        assertEquals((0 until 40).toList(), plan.flatMap { it.firstPage..it.lastPage })
    }

    @Test
    fun `deep sections do not cut chapters into scraps`() {
        val plan = PdfChapterPlanner.plan(
            10,
            listOf(entry("A", 0), entry("A.1", 2, 1), entry("A.1.a", 3, 2), entry("B", 5))
        )
        assertEquals(listOf("A", "A.1", "B"), plan.map { it.title })
    }

    @Test
    fun `a single top entry counts one level deeper`() {
        val plan = PdfChapterPlanner.plan(
            10,
            listOf(entry("The Book", 0), entry("Part 1", 0, 1), entry("Ch 1", 1, 2), entry("Ch 2", 4, 2))
        )
        assertEquals(listOf("The Book", "Ch 1", "Ch 2"), plan.map { it.title })
    }

    @Test
    fun `without bookmarks pages go in batches`() {
        assertEquals(
            listOf(PdfChapterPlan(null, 0, 14), PdfChapterPlan(null, 15, 29), PdfChapterPlan(null, 30, 31)),
            PdfChapterPlanner.plan(32, emptyList())
        )
    }

    @Test
    fun `blank bookmark titles are no titles`() {
        assertEquals(listOf<String?>(null), PdfChapterPlanner.plan(3, listOf(entry("  ", 0))).map { it.title })
    }

    @Test
    fun `an empty document plans nothing`() {
        assertTrue(PdfChapterPlanner.plan(0, listOf(entry("A", 0))).isEmpty())
    }
}
