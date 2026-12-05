package com.inkspire.ebookreader.worker.pdf

import android.graphics.Bitmap
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition

/**
 * Pulls the paragraphs and images out of a range of a PDF's pages, in reading order, for [PdfTextAssembler] to finish.
 *
 * pdfbox reads a page's images as it meets them in the content stream but writes its text only once the whole page is
 * read, so the two are collected apart, each with how far down the page it starts, and put together at the page's end.
 *
 * An image is decoded scaled down by a power of two to fit [maxImageWidth]. One drawn several times, such as a logo, is
 * saved once: [savedImages] maps it to its path, and is shared across the chapters of one document. Images smaller than
 * [minImageSize] pixels on a side are rules and bullets, not pictures, and are skipped. [saveImage] is told whether the
 * image has transparency to keep, and returns null when it could not store it.
 */
internal class PdfContentStripper(
    private val savedImages: MutableMap<COSBase, String>,
    private val maxImageWidth: Int,
    private val saveImage: (bitmap: Bitmap, hasTransparency: Boolean) -> String?,
) : PDFTextStripper() {
    private val minImageSize = 16
    private val pages = mutableListOf<List<PdfBlock>>()
    private val paragraphs = mutableListOf<PlacedBlock>()
    private val images = mutableListOf<PlacedBlock>()
    private val lines = mutableListOf<String>()
    private val line = StringBuilder()
    private var paragraphTop: Float? = null
    private var pageHeight = 0f

    /** Images that could not be decoded or stored, in the pages extracted so far. */
    var unreadableImages = 0
        private set

    init {
        sortByPosition = true
    }

    /** The stored paragraphs and image paths of pages [firstPage] to [lastPage], counting from 0, both included. */
    fun extract(document: PDDocument, firstPage: Int, lastPage: Int): List<String> {
        pages.clear()
        startPage = firstPage + 1
        endPage = lastPage + 1
        getText(document)
        return PdfTextAssembler.finish(pages)
    }

    override fun startPage(page: PDPage) {
        super.startPage(page)
        paragraphs.clear()
        images.clear()
        lines.clear()
        line.setLength(0)
        paragraphTop = null
        pageHeight = page.cropBox.height
    }

    override fun endPage(page: PDPage) {
        flushParagraph()
        pages += PdfTextAssembler.interleave(paragraphs, images)
        super.endPage(page)
    }

    override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
        if (paragraphTop == null) paragraphTop = textPositions?.firstOrNull()?.let { it.yDirAdj - it.heightDir }
        line.append(text.orEmpty())
    }

    override fun writeWordSeparator() {
        line.append(' ')
    }

    override fun writeLineSeparator() {
        lines += line.toString()
        line.setLength(0)
    }

    override fun writeParagraphEnd() {
        flushParagraph()
    }

    override fun processOperator(operator: Operator, operands: List<COSBase>) {
        if (operator.name == "Do") {
            val xObject = (operands.firstOrNull() as? COSName)?.let { name ->
                try {
                    resources?.getXObject(name)
                } catch (_: Exception) {
                    null
                }
            }
            if (xObject is PDImageXObject) {
                placeImage(xObject)
                return
            }
        }
        super.processOperator(operator, operands)
    }

    private fun flushParagraph() {
        if (line.isNotEmpty()) writeLineSeparator()
        PdfTextAssembler.paragraph(lines)?.let { paragraphs += PlacedBlock(paragraphTop ?: 0f, PdfBlock.Text(it)) }
        lines.clear()
        paragraphTop = null
    }

    /** The image's top edge comes from where the current transformation puts the unit square it is drawn into. */
    private fun placeImage(image: PDImageXObject) {
        if (image.width < minImageSize || image.height < minImageSize) return
        val path = savedImages[image.cosObject] ?: decodeAndSave(image)?.also { savedImages[image.cosObject] = it }
        if (path == null) {
            unreadableImages++
            return
        }
        val matrix = graphicsState.currentTransformationMatrix
        val top = pageHeight - maxOf(matrix.translateY, matrix.translateY + matrix.scaleY)
        images += PlacedBlock(top, PdfBlock.Image(path))
    }

    private fun decodeAndSave(image: PDImageXObject): String? {
        var subsampling = 1
        while (image.width / subsampling > maxImageWidth) subsampling *= 2
        val bitmap = try {
            if (subsampling == 1) image.image else image.getImage(null, subsampling)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        return saveImage(bitmap, hasTransparency(image))
    }

    /** Asked of the PDF, not the bitmap: pdfbox decodes every image with an alpha channel, opaque or not. */
    private fun hasTransparency(image: PDImageXObject): Boolean = try {
        image.softMask != null || image.mask != null || image.colorKeyMask != null || image.isStencil
    } catch (_: Exception) {
        true
    }
}
