package com.inkspire.ebookreader.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.inkspire.ebookreader.R
import com.inkspire.ebookreader.data.database.model.BookEntity
import com.inkspire.ebookreader.data.database.model.ChapterContentEntity
import com.inkspire.ebookreader.data.database.model.TableOfContentEntity
import com.inkspire.ebookreader.domain.model.Book
import com.inkspire.ebookreader.domain.repository.BookRepository
import com.inkspire.ebookreader.domain.repository.ChapterRepository
import com.inkspire.ebookreader.domain.repository.ImagePathRepository
import com.inkspire.ebookreader.domain.repository.TableOfContentRepository
import com.inkspire.ebookreader.util.BitmapUtil
import com.inkspire.ebookreader.util.FilePickerUtil
import com.inkspire.ebookreader.worker.pdf.PdfBookTitle
import com.inkspire.ebookreader.worker.pdf.PdfChapterPlan
import com.inkspire.ebookreader.worker.pdf.PdfChapterPlanner
import com.inkspire.ebookreader.worker.pdf.PdfContentStripper
import com.inkspire.ebookreader.worker.pdf.PdfOutlineEntry
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Imports one PDF in one of two ways, chosen by [SPECIAL_INTENT_KEY]: each page rendered as an image, which keeps its
 * layout, or its text and pictures extracted into paragraphs, which reflows. [PdfChapterPlanner] decides the chapters for
 * both from the outline.
 *
 * The file is copied to the cache first, because both pdfbox and [PdfRenderer] need to seek in it. Page mode reads the
 * outline through pdfbox but renders through [PdfRenderer], so a file pdfbox cannot parse still imports as pages.
 *
 * A book's row has to exist before its chapters can, so an interrupted import leaves a partial book behind; its saved
 * chapters then fall short of its total, which is how the next attempt tells it apart from a finished one.
 */
class PDFImportWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    companion object {
        const val INPUT_URI_KEY = "input_uri"
        const val ORIGINAL_FILENAME_KEY = "original_filename"

        /** "TEXT" extracts text and pictures; anything else renders pages. */
        const val SPECIAL_INTENT_KEY = "special_intent"

        private const val PROGRESS_CHANNEL_ID = "book_import_progress_channel"
        private const val COMPLETION_CHANNEL_ID = "book_import_completion_channel"

        /** Rendered page width in pixels, enough for a tablet; a page's own size in points would be 72 DPI. */
        private const val PAGE_WIDTH = 1600

        /** Caps a rendered page's height in pixels, so a long scroll-like page cannot exhaust memory. */
        private const val MAX_PAGE_HEIGHT = 6400
        private const val COVER_WIDTH = 600
        private const val MAX_IMAGE_WIDTH = 2048

        /** Outlines are trees that a broken file can make cyclic, so walking one stops after this many entries. */
        private const val MAX_OUTLINE_ENTRIES = 5000
    }

    private enum class Mode(val fileType: String) { PAGES("pdf/images"), TEXT("pdf/normal") }

    private sealed interface Outcome {
        data class Imported(val mode: Mode, val unreadable: Int) : Outcome
        data class Failed(@param:StringRes val reason: Int) : Outcome
    }

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val notificationId = System.currentTimeMillis().toInt()
    private val completionNotificationId = notificationId + 1
    private val bookRepository: BookRepository by inject()
    private val tableOfContentsRepository: TableOfContentRepository by inject()
    private val chapterRepository: ChapterRepository by inject()
    private val imagePathRepository: ImagePathRepository by inject()
    private var fileName: String = ""
    private var finalBookTitle: String = ""
    private var finalBookId: String = ""
    private var insertedBook = false

    init {
        createNotificationChannel(PROGRESS_CHANNEL_ID, context.getString(R.string.channel_import_progress_name))
        createNotificationChannel(COMPLETION_CHANNEL_ID, context.getString(R.string.channel_import_completion_name))
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val uriString = inputData.getString(INPUT_URI_KEY)
        fileName = inputData.getString(ORIGINAL_FILENAME_KEY)
            ?: uriString?.let { FilePickerUtil.getFileName(context, it.toUri()) }
            ?: ""
        val mode = if (inputData.getString(SPECIAL_INTENT_KEY) == "TEXT") Mode.TEXT else Mode.PAGES
        setForeground(
            getForegroundInfoCompat(
                createProgressNotificationBuilder(fileName, context.getString(R.string.status_starting)).build()
            )
        )

        val outcome = try {
            if (uriString == null) Outcome.Failed(R.string.error_read_file) else importPdf(uriString, mode)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { removeInsertedBook() }
            throw e
        } catch (_: OutOfMemoryError) {
            Outcome.Failed(R.string.error_out_of_memory)
        } catch (e: Exception) {
            e.printStackTrace()
            Outcome.Failed(R.string.error_unexpected)
        }
        if (outcome is Outcome.Failed) removeInsertedBook()

        sendCompletionNotification(outcome)
        Result.success()
    }

    private suspend fun importPdf(uriString: String, mode: Mode): Outcome {
        updateProgressNotification(context.getString(R.string.status_reading_file), null)
        val copy = File.createTempFile("pdf_import_", ".pdf", context.cacheDir)
        try {
            val copied = context.contentResolver.openInputStream(uriString.toUri())?.use { input ->
                copy.outputStream().use { input.copyTo(it) }
            }
            if (copied == null) return Outcome.Failed(R.string.error_read_file)

            val document = try {
                PDDocument.load(copy, MemoryUsageSetting.setupTempFileOnly())
            } catch (_: InvalidPasswordException) {
                return Outcome.Failed(R.string.error_pdf_password)
            } catch (e: IOException) {
                if (mode == Mode.TEXT) return Outcome.Failed(R.string.error_invalid_format)
                null
            }
            return try {
                openRenderer(copy).use { renderer ->
                    if (renderer == null && mode == Mode.PAGES) return Outcome.Failed(R.string.error_invalid_format)
                    importDocument(uriString, mode, document, renderer)
                }
            } catch (_: SecurityException) {
                Outcome.Failed(R.string.error_pdf_password)
            } finally {
                document?.close()
            }
        } finally {
            copy.delete()
        }
    }

    /** Null when Android cannot render the file. A password-locked file throws [SecurityException] instead. */
    private fun openRenderer(file: File): PdfRenderer? {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            PdfRenderer(descriptor)
        } catch (e: SecurityException) {
            descriptor.close()
            throw e
        } catch (_: IOException) {
            descriptor.close()
            null
        }
    }

    private suspend fun importDocument(uriString: String, mode: Mode, document: PDDocument?, renderer: PdfRenderer?): Outcome {
        updateProgressNotification(context.getString(R.string.status_analyzing), null)
        val pageCount = document?.numberOfPages ?: renderer?.pageCount ?: 0
        val plan = PdfChapterPlanner.plan(pageCount, document?.let(::readOutline).orEmpty())
        if (plan.isEmpty()) return Outcome.Failed(R.string.error_no_content)

        val info = document?.documentInformation
        finalBookTitle = PdfBookTitle.choose(info?.title, fileName)
        val authors = info?.author?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        finalBookId = bookIdOf(finalBookTitle + authors.joinToString(prefix = "|", separator = "|") + "|$pageCount")

        val existing = findExistingBook()
        if (existing != null) {
            if (isComplete(existing)) return Outcome.Failed(R.string.error_book_already_exists)
            removeBook(existing)
        }

        val coverPath = renderer?.let { renderPage(it, 0, COVER_WIDTH, "cover_$finalBookId") }
        insertBook(uriString, authors, info?.subject, plan.size, mode, coverPath)

        return when (mode) {
            Mode.PAGES -> importPages(renderer!!, plan)
            Mode.TEXT -> importText(document!!, plan)
        }
    }

    private suspend fun importPages(renderer: PdfRenderer, plan: List<PdfChapterPlan>): Outcome {
        val pageCount = plan.last().lastPage + 1
        var unreadable = 0
        var chapterCount = 0
        plan.forEach { chapter ->
            val paths = (chapter.firstPage..chapter.lastPage).mapNotNull { pageIndex ->
                updateProgressNotification(
                    context.getString(R.string.placeholder_pdf_page_range_fmt, pageIndex + 1, pageCount),
                    (pageIndex + 1) * 100 / pageCount
                )
                renderPage(renderer, pageIndex, PAGE_WIDTH, "image_${finalBookId}_page_${pageIndex + 1}")
                    .also { if (it == null) unreadable++ }
            }
            if (paths.isEmpty()) return@forEach
            saveChapter(titleOf(chapter), chapterCount, paths, paths)
            chapterCount++
        }
        return finish(chapterCount, Mode.PAGES, unreadable)
    }

    private suspend fun importText(document: PDDocument, plan: List<PdfChapterPlan>): Outcome {
        val savedImages = mutableMapOf<COSBase, String>()
        var imageCount = 0
        var unreadable = 0
        var chapterCount = 0
        plan.forEachIndexed { planIndex, chapter ->
            val title = titleOf(chapter)
            updateProgressNotification(
                context.getString(R.string.status_processing_progress_fmt, planIndex + 1, plan.size, title.take(30)),
                (planIndex + 1) * 100 / plan.size
            )
            val newImages = mutableListOf<String>()
            val stripper = PdfContentStripper(savedImages, MAX_IMAGE_WIDTH) { bitmap, hasTransparency ->
                // JPEG has no alpha, and Android fills it with black.
                val format = if (hasTransparency) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                saveBitmap(bitmap, "image_${finalBookId}_${imageCount++}", format)?.also(newImages::add)
            }
            val content = try {
                stripper.extract(document, chapter.firstPage, chapter.lastPage)
            } catch (e: Exception) {
                e.printStackTrace()
                unreadable++
                imagePathRepository.saveImagePath(finalBookId, newImages)
                return@forEachIndexed
            }
            if (content.isEmpty()) return@forEachIndexed
            saveChapter(title, chapterCount, content, newImages)
            chapterCount++
        }
        return finish(chapterCount, Mode.TEXT, unreadable)
    }

    private suspend fun finish(chapterCount: Int, mode: Mode, unreadable: Int): Outcome {
        if (chapterCount == 0) return Outcome.Failed(R.string.error_no_content)
        bookRepository.saveBookInfoTotalChapter(finalBookId, chapterCount)
        return Outcome.Imported(mode, unreadable)
    }

    private fun titleOf(chapter: PdfChapterPlan): String = chapter.title ?: if (chapter.firstPage == chapter.lastPage) {
        context.getString(R.string.placeholder_pdf_page_fmt, chapter.firstPage + 1)
    } else {
        context.getString(R.string.placeholder_pdf_page_range_fmt, chapter.firstPage + 1, chapter.lastPage + 1)
    }

    /**
     * Renders a page [width] pixels wide on white, as pages assume paper behind them, and stores it as JPEG. Returns null
     * when the page could not be rendered or stored.
     */
    private fun renderPage(renderer: PdfRenderer, index: Int, width: Int, name: String): String? = try {
        renderer.openPage(index).use { page ->
            if (page.width <= 0 || page.height <= 0) return null
            var scale = width.toFloat() / page.width
            if (page.height * scale > MAX_PAGE_HEIGHT) scale = MAX_PAGE_HEIGHT.toFloat() / page.height
            val bitmap = createBitmap((page.width * scale).roundToInt(), (page.height * scale).roundToInt())
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, Matrix().apply { setScale(scale, scale) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            saveBitmap(bitmap, name, Bitmap.CompressFormat.JPEG)
        }
    } catch (_: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        if (e is SecurityException) throw e
        null
    }

    /** Stores and recycles [bitmap]; null when it could not be written. */
    private fun saveBitmap(bitmap: Bitmap, name: String, format: Bitmap.CompressFormat): String? {
        val path = BitmapUtil.saveBitmapToPrivateStorage(
            context = context,
            bitmap = bitmap,
            compressType = format,
            quality = 85,
            filenameWithoutExtension = name
        )
        bitmap.recycle()
        return path.takeUnless { it.startsWith("error") }
    }

    /** The outline's entries in document order, each with the page it points at; one pointing nowhere is left out. */
    private fun readOutline(document: PDDocument): List<PdfOutlineEntry> {
        val entries = mutableListOf<PdfOutlineEntry>()
        val visited = HashSet<PDOutlineItem>()
        fun walk(first: PDOutlineItem?, depth: Int) {
            var item = first
            while (item != null && entries.size < MAX_OUTLINE_ENTRIES && visited.add(item)) {
                val pageIndex = pageIndexOf(document, item)
                if (pageIndex >= 0) entries += PdfOutlineEntry(item.title, pageIndex, depth)
                walk(item.firstChild, depth + 1)
                item = item.nextSibling
            }
        }
        try {
            walk(document.documentCatalog?.documentOutline?.firstChild, 0)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return entries
    }

    private fun pageIndexOf(document: PDDocument, item: PDOutlineItem): Int = try {
        val destination = item.destination ?: (item.action as? PDActionGoTo)?.destination
        pageOf(document, destination)?.let { document.pages.indexOf(it) } ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun pageOf(document: PDDocument, destination: PDDestination?): PDPage? {
        val pageDestination = when (destination) {
            is PDPageDestination -> destination
            is PDNamedDestination -> document.documentCatalog?.findNamedDestinationPage(destination)
            else -> null
        } ?: return null
        return pageDestination.page ?: pageDestination.pageNumber.takeIf { it >= 0 }?.let(document::getPage)
    }

    private suspend fun saveChapter(title: String, index: Int, content: List<String>, imagePaths: List<String>) {
        tableOfContentsRepository.saveTableOfContent(
            TableOfContentEntity(bookId = finalBookId, title = title, index = index)
        )
        chapterRepository.saveChapterContent(
            ChapterContentEntity(tocId = index, bookId = finalBookId, chapterTitle = title, content = content)
        )
        if (imagePaths.isNotEmpty()) imagePathRepository.saveImagePath(finalBookId, imagePaths)
    }

    private fun bookIdOf(identity: String): String =
        BigInteger(1, MessageDigest.getInstance("MD5").digest(identity.toByteArray()))
            .toString(16)
            .padStart(32, '0')

    /** PDFs imported by older versions are identified by their file name, so they are looked up that way too. */
    private suspend fun findExistingBook(): Book? =
        bookRepository.getBook(finalBookId) ?: bookRepository.getBook(bookIdOf(fileName))

    private suspend fun isComplete(book: Book): Boolean =
        tableOfContentsRepository.getTableOfContents(book.id).size >= book.totalChapter

    private suspend fun insertBook(
        uriString: String,
        authors: List<String>,
        description: String?,
        plannedChapters: Int,
        mode: Mode,
        coverPath: String?,
    ) {
        val coverImagePath = coverPath ?: "error"
        bookRepository.insertBook(
            BookEntity(
                bookId = finalBookId,
                title = finalBookTitle,
                coverImagePath = coverImagePath,
                authors = authors,
                description = description?.takeIf { it.isNotBlank() },
                totalChapter = plannedChapters,
                currentChapter = 0,
                currentParagraph = 0,
                isFavorite = false,
                storagePath = uriString,
                isEditable = false,
                fileType = mode.fileType
            )
        )
        insertedBook = true
        bookRepository.updateRecentRead(finalBookId)
        imagePathRepository.saveImagePath(finalBookId, listOf(coverImagePath))
    }

    private suspend fun removeInsertedBook() {
        if (!insertedBook) return
        bookRepository.getBook(finalBookId)?.let { removeBook(it) }
        insertedBook = false
    }

    private suspend fun removeBook(book: Book) {
        imagePathRepository.getImagePathsByBookIds(listOf(book.id)).forEach {
            BitmapUtil.deleteImageFromPrivateStorage(it.imagePath)
        }
        imagePathRepository.deleteByBookIds(listOf(book.id))
        bookRepository.deleteBooks(listOf(book))
    }

    private fun createNotificationChannel(channelId: String, channelName: String) {
        if (notificationManager.getNotificationChannel(channelId) == null) {
            val importance =
                if (channelId == PROGRESS_CHANNEL_ID) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_DEFAULT
            val channel = NotificationChannel(channelId, channelName, importance).apply {
                description = context.getString(R.string.channel_import_desc)
                if (channelId == PROGRESS_CHANNEL_ID) setSound(null, null)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createProgressNotificationBuilder(name: String, message: String): NotificationCompat.Builder {
        val displayName = name.substringBeforeLast('.')
        return NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(
                context.getString(
                    R.string.notification_title_importing_fmt,
                    displayName.take(35) + if (displayName.length > 35) "..." else ""
                )
            )
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
    }

    private suspend fun updateProgressNotification(message: String, progress: Int?) {
        val builder = createProgressNotificationBuilder(finalBookTitle.ifEmpty { fileName }, message)
        if (progress != null) builder.setProgress(100, progress.coerceIn(0, 100), false)
        else builder.setProgress(0, 0, true)
        try {
            setForeground(getForegroundInfoCompat(builder.build()))
        } catch (_: Exception) {
            notificationManager.notify(notificationId, builder.build())
        }
    }

    private fun sendCompletionNotification(outcome: Outcome) {
        val displayTitle = finalBookTitle.ifEmpty { fileName.substringBeforeLast('.') }
            .ifEmpty { context.getString(R.string.error_default_title) }
        val title = context.getString(
            if (outcome is Outcome.Imported) R.string.result_success_title else R.string.result_failed_title
        )
        val text = when (outcome) {
            is Outcome.Imported -> if (outcome.unreadable == 0) {
                context.getString(R.string.result_success_msg_fmt, displayTitle)
            } else {
                context.resources.getQuantityString(
                    if (outcome.mode == Mode.PAGES) R.plurals.result_partial_pages_msg_fmt else R.plurals.result_partial_msg_fmt,
                    outcome.unreadable,
                    displayTitle,
                    outcome.unreadable
                )
            }
            is Outcome.Failed ->
                context.getString(R.string.error_detailed_fmt, displayTitle, context.getString(outcome.reason))
        }
        val builder = NotificationCompat.Builder(context, COMPLETION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
        notificationManager.notify(completionNotificationId, builder.build())
        notificationManager.cancel(notificationId)
    }

    private fun getForegroundInfoCompat(notification: Notification): ForegroundInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }
}
