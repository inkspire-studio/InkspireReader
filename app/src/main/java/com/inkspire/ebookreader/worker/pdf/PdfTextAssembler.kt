package com.inkspire.ebookreader.worker.pdf

import com.inkspire.ebookreader.util.StoredText

/** One unit of an extracted chapter: a paragraph as plain text, or a saved image's path. */
internal sealed interface PdfBlock {
    data class Text(val text: String) : PdfBlock
    data class Image(val path: String) : PdfBlock
}

/** A block and how far down its page it starts, in points from the top. */
internal data class PlacedBlock(val top: Float, val block: PdfBlock)

/**
 * Turns the lines and images pulled out of a PDF's pages into stored paragraphs.
 *
 * A PDF holds no paragraphs, only positioned lines, so this undoes what layout did: a word hyphenated across a line break
 * is joined again, a paragraph a page break cut in two is one paragraph, and a line that is nothing but a page number is
 * dropped.
 */
internal object PdfTextAssembler {
    private val pageNumber = Regex("""^\d{1,4}$""")
    private val whitespace = Regex("""\s+""")
    private val sentenceEnd = Regex("""[.!?:;"”’)\]…]$""")

    /** The paragraph [lines] make, or null when they hold no text or only a page number. */
    fun paragraph(lines: List<String>): String? {
        val text = StringBuilder()
        lines.map { it.replace(whitespace, " ").trim() }.filter { it.isNotEmpty() }.forEach { line ->
            if (text.isEmpty()) {
                text.append(line)
            } else if (endsWithHyphenatedWord(text)) {
                // A break inside a word drops its hyphen; before a capital the hyphen is the word's own, as in Anglo-Saxon.
                if (line.first().isLowerCase()) text.setLength(text.length - 1)
                text.append(line)
            } else {
                text.append(' ').append(line)
            }
        }
        return text.toString().takeIf { it.isNotEmpty() && !pageNumber.matches(it) }
    }

    /**
     * Puts a page's images between its paragraphs by how far down the page each starts. Paragraph order is kept as
     * extracted, since columns make position a poor guide to it: an image goes ahead of the first paragraph below it.
     */
    fun interleave(paragraphs: List<PlacedBlock>, images: List<PlacedBlock>): List<PdfBlock> {
        val pending = ArrayDeque(images.sortedBy { it.top })
        val blocks = mutableListOf<PdfBlock>()
        paragraphs.forEach { paragraph ->
            while (pending.isNotEmpty() && pending.first().top <= paragraph.top) blocks += pending.removeFirst().block
            blocks += paragraph.block
        }
        pending.forEach { blocks += it.block }
        return blocks
    }

    /** Joins the pages of a chapter, in order, into stored paragraphs. */
    fun finish(pages: List<List<PdfBlock>>): List<String> {
        val blocks = mutableListOf<PdfBlock>()
        pages.forEach { page ->
            val last = blocks.lastOrNull()
            val first = page.firstOrNull()
            if (last is PdfBlock.Text && first is PdfBlock.Text && continuesAcrossPage(last.text, first.text)) {
                blocks[blocks.lastIndex] = PdfBlock.Text(paragraph(listOf(last.text, first.text))!!)
                blocks += page.drop(1)
            } else {
                blocks += page
            }
        }
        return blocks.map {
            when (it) {
                is PdfBlock.Text -> StoredText.encode(it.text)
                is PdfBlock.Image -> it.path
            }
        }
    }

    private fun continuesAcrossPage(previous: String, next: String): Boolean =
        !sentenceEnd.containsMatchIn(previous) && next.first().isLowerCase()

    private fun endsWithHyphenatedWord(text: CharSequence): Boolean =
        text.length >= 2 && text.last() == '-' && text[text.length - 2].isLetter()
}
