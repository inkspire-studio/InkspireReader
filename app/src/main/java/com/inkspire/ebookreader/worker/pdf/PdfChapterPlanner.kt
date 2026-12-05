package com.inkspire.ebookreader.worker.pdf

/** One bookmark of a PDF's outline, in document order. [pageIndex] counts from 0; [depth] is 0 at the outline's top. */
internal data class PdfOutlineEntry(val title: String?, val pageIndex: Int, val depth: Int)

/**
 * The pages one chapter holds, counting from 0 and both ends included. A null [title] means no bookmark names the pages,
 * so the caller names them by their range.
 */
internal data class PdfChapterPlan(val title: String?, val firstPage: Int, val lastPage: Int)

/**
 * Decides which chapters a PDF becomes, so that every page lands in exactly one of them however its outline is built.
 *
 * Bookmarks only mark where a chapter starts. Pages ahead of the first one are a chapter of their own, and bookmarks on the
 * same page make one chapter, named by the first. Only the outline's top two levels count, since deeper ones are sections
 * that would cut a chapter into scraps; an outline whose top is a single entry, usually the book's own title, counts one
 * level deeper. Without usable bookmarks, pages go in fixed batches.
 */
internal object PdfChapterPlanner {
    const val PAGES_PER_BATCH = 15

    fun plan(pageCount: Int, outline: List<PdfOutlineEntry>, pagesPerBatch: Int = PAGES_PER_BATCH): List<PdfChapterPlan> {
        if (pageCount <= 0) return emptyList()
        val maxDepth = if (outline.count { it.depth == 0 } == 1) 2 else 1
        val starts = outline
            .filter { it.depth <= maxDepth && it.pageIndex in 0 until pageCount }
            .sortedBy { it.pageIndex }
            .distinctBy { it.pageIndex }
        if (starts.isEmpty()) return batches(pageCount, pagesPerBatch)

        val chapters = mutableListOf<PdfChapterPlan>()
        if (starts.first().pageIndex > 0) chapters += PdfChapterPlan(null, 0, starts.first().pageIndex - 1)
        starts.forEachIndexed { index, entry ->
            val last = starts.getOrNull(index + 1)?.pageIndex?.minus(1) ?: (pageCount - 1)
            chapters += PdfChapterPlan(entry.title?.trim()?.takeIf { it.isNotEmpty() }, entry.pageIndex, last)
        }
        return chapters
    }

    private fun batches(pageCount: Int, pagesPerBatch: Int): List<PdfChapterPlan> =
        (0 until pageCount step pagesPerBatch).map { first ->
            PdfChapterPlan(null, first, minOf(first + pagesPerBatch, pageCount) - 1)
        }
}
