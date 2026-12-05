package com.inkspire.ebookreader.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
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
import com.inkspire.ebookreader.worker.cbz.ComicChapter
import com.inkspire.ebookreader.worker.cbz.ComicInfo
import com.inkspire.ebookreader.worker.cbz.ComicPagePlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.asset.ContainerAsset
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.resource.Resource
import org.readium.r2.shared.util.toAbsoluteUrl
import org.readium.r2.shared.util.use
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Imports one comic archive (CBZ): [ComicPagePlanner] decides its chapters from the entry names, and [ComicInfo] names it.
 *
 * Readium only opens the archive. Its own comic parser is not used, because the planner has to see every entry to order
 * pages and folders the way a person counts them.
 *
 * Pages are stored as their original bytes when they fit, so a JPEG is not compressed a second time. A book's row has to
 * exist before its chapters can, so an interrupted import leaves a partial book behind; its saved chapters then fall short
 * of its total, which is how the next attempt tells it apart from a finished one.
 */
class CBZImportWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    companion object {
        const val INPUT_URI_KEY = "input_uri"
        private const val PROGRESS_CHANNEL_ID = "book_import_progress_channel"
        private const val COMPLETION_CHANNEL_ID = "book_import_completion_channel"

        /**
         * Wider pages are scaled down, in pixels. Height is not limited: a vertical strip is meant to be scrolled, and
         * shrinking it to fit a height would leave it a sliver.
         */
        private const val MAX_PAGE_WIDTH = 2048
        private const val MAX_COVER_DIMENSION = 1024
        private val passThroughExtensions = mapOf(
            "image/jpeg" to "jpg",
            "image/png" to "png",
            "image/webp" to "webp",
            "image/gif" to "gif",
        )
    }

    private sealed interface Outcome {
        data class Imported(val unreadablePages: Int) : Outcome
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
    private var finalBookTitle: String = ""
    private var finalBookId: String = ""
    private var insertedBook = false

    init {
        createNotificationChannel(PROGRESS_CHANNEL_ID, context.getString(R.string.channel_import_progress_name))
        createNotificationChannel(COMPLETION_CHANNEL_ID, context.getString(R.string.channel_import_completion_name))
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val initialNotification = createProgressNotificationBuilder(
            fileName = finalBookTitle,
            message = context.getString(R.string.status_starting)
        ).build()
        setForeground(getForegroundInfoCompat(initialNotification))

        val outcome = try {
            importComic()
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

    private suspend fun importComic(): Outcome {
        val uriString = inputData.getString(INPUT_URI_KEY) ?: return Outcome.Failed(R.string.error_read_file)
        val url = uriString.toUri().toAbsoluteUrl() ?: return Outcome.Failed(R.string.error_read_file)
        val assetRetriever = AssetRetriever(context.contentResolver, DefaultHttpClient())
        val asset = assetRetriever.retrieve(url).getOrElse { return Outcome.Failed(R.string.error_read_file) }
        return asset.use {
            if (asset !is ContainerAsset) return Outcome.Failed(R.string.error_invalid_format)
            importArchive(asset.container, uriString)
        }
    }

    private suspend fun importArchive(container: Container<Resource>, uriString: String): Outcome {
        updateProgressNotification(finalBookTitle, context.getString(R.string.status_analyzing), null)
        val urlsByEntry = container.entries.associateBy { it.toString() }
        val plan = ComicPagePlanner.plan(urlsByEntry.keys.toList())
        if (plan.isEmpty()) return Outcome.Failed(R.string.error_no_content)

        val info = readComicInfo(container)
        finalBookTitle = info?.title
            ?: FilePickerUtil.getFileName(context, uriString.toUri()).substringBeforeLast('.')
        val authors = info?.writers.orEmpty()
        finalBookId = bookIdOf(finalBookTitle + authors.joinToString(prefix = "|", separator = "|"))

        val existing = findExistingBook(authors)
        if (existing != null) {
            if (isComplete(existing)) return Outcome.Failed(R.string.error_book_already_exists)
            removeBook(existing)
        }

        val coverBytes = plan.first().pages.firstNotNullOfOrNull { page -> urlsByEntry[page.entry]?.let { readBytes(container, it) } }
        insertBook(uriString, authors, info?.summary, plan.size, coverBytes)

        var chapterCount = 0
        var unreadable = 0
        plan.forEachIndexed { planIndex, chapter ->
            val title = chapter.title ?: finalBookTitle
            updateProgressNotification(
                fileName = finalBookTitle,
                message = context.getString(R.string.status_processing_item_fmt, title),
                progress = (planIndex + 1) * 100 / plan.size
            )
            val pagePaths = savePages(container, urlsByEntry, chapter, chapterCount)
            unreadable += chapter.pages.size - pagePaths.size
            if (pagePaths.isEmpty()) return@forEachIndexed
            saveChapter(title, chapterCount, pagePaths)
            chapterCount++
        }

        if (chapterCount == 0) return Outcome.Failed(R.string.error_no_content)
        bookRepository.saveBookInfoTotalChapter(finalBookId, chapterCount)
        return Outcome.Imported(unreadable)
    }

    /** The stored paths of the chapter's pages that could be read, in order. A page that cannot be read is left out. */
    private suspend fun savePages(
        container: Container<Resource>,
        urlsByEntry: Map<String, Url>,
        chapter: ComicChapter,
        chapterIndex: Int,
    ): List<String> = chapter.pages.mapIndexedNotNull { pageIndex, page ->
        val bytes = urlsByEntry[page.entry]?.let { readBytes(container, it) } ?: return@mapIndexedNotNull null
        savePage(bytes, "image_${finalBookId}_${chapterIndex}_$pageIndex")
    }

    private suspend fun readBytes(container: Container<Resource>, url: Url): ByteArray? =
        container[url]?.use { resource -> resource.read().getOrNull() }

    /**
     * Keeps a page's original bytes when its format is one the reader shows and it is narrow enough; otherwise decodes it,
     * scaled down by a power of two to fit [MAX_PAGE_WIDTH], and stores it again. Transparent pages stay PNG: JPEG has no
     * alpha, and Android fills it with black. Returns null when the bytes are not an image Android can read.
     */
    private fun savePage(bytes: ByteArray, name: String): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val extension = passThroughExtensions[bounds.outMimeType]
        if (extension != null && bounds.outWidth <= MAX_PAGE_WIDTH) {
            val file = File(context.filesDir, "$name.$extension")
            return try {
                file.writeBytes(bytes)
                file.absolutePath
            } catch (_: IOException) {
                file.delete()
                null
            }
        }

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > MAX_PAGE_WIDTH) sampleSize *= 2
        val bitmap = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        return saveBitmap(bitmap, name)
    }

    private fun saveBitmap(bitmap: Bitmap, name: String): String? {
        val path = BitmapUtil.saveBitmapToPrivateStorage(
            context = context,
            bitmap = bitmap,
            compressType = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
            quality = 85,
            filenameWithoutExtension = name
        )
        bitmap.recycle()
        return path.takeUnless { it.startsWith("error") }
    }

    /** The archive's `ComicInfo.xml`, wherever it sits; tools disagree on whether it goes at the root. */
    private suspend fun readComicInfo(container: Container<Resource>): ComicInfo? =
        container.entries
            .filter { it.filename.equals("ComicInfo.xml", ignoreCase = true) }
            .minByOrNull { it.toString().count { char -> char == '/' } }
            ?.let { readBytes(container, it) }
            ?.let(ComicInfo::parse)

    private suspend fun saveChapter(title: String, index: Int, pagePaths: List<String>) {
        tableOfContentsRepository.saveTableOfContent(
            TableOfContentEntity(bookId = finalBookId, title = title, index = index)
        )
        chapterRepository.saveChapterContent(
            ChapterContentEntity(tocId = index, bookId = finalBookId, chapterTitle = title, content = pagePaths)
        )
        imagePathRepository.saveImagePath(finalBookId, pagePaths)
    }

    private fun bookIdOf(identity: String): String =
        BigInteger(1, MessageDigest.getInstance("MD5").digest(identity.toByteArray()))
            .toString(16)
            .padStart(32, '0')

    /** Comics imported by older versions are identified by title alone, so they are looked up that way too. */
    private suspend fun findExistingBook(authors: List<String>): Book? =
        bookRepository.getBook(finalBookId)
            ?: bookRepository.getBook(bookIdOf(finalBookTitle))?.takeIf { it.authors == authors }

    private suspend fun isComplete(book: Book): Boolean =
        tableOfContentsRepository.getTableOfContents(book.id).size >= book.totalChapter

    /** The cover is a smaller copy of the first page, kept apart so that changing the cover never deletes a page. */
    private suspend fun insertBook(
        uriString: String,
        authors: List<String>,
        description: String?,
        plannedChapters: Int,
        coverBytes: ByteArray?,
    ) {
        val coverImagePath = coverBytes
            ?.inputStream()
            ?.use { BitmapUtil.decodeSampledBitmapFromStream(it, MAX_COVER_DIMENSION, MAX_COVER_DIMENSION) }
            ?.let { saveBitmap(it, "cover_$finalBookId") }
            ?: "error"
        bookRepository.insertBook(
            BookEntity(
                bookId = finalBookId,
                title = finalBookTitle,
                coverImagePath = coverImagePath,
                authors = authors,
                description = description,
                totalChapter = plannedChapters,
                currentChapter = 0,
                currentParagraph = 0,
                isFavorite = false,
                storagePath = uriString,
                isEditable = false,
                fileType = "cbz"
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

    private fun createProgressNotificationBuilder(
        fileName: String,
        message: String
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(
                context.getString(
                    R.string.notification_title_importing_fmt,
                    fileName.take(40) + if (fileName.length > 40) "..." else ""
                )
            )
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
    }

    private suspend fun updateProgressNotification(
        fileName: String,
        message: String,
        progress: Int?
    ) {
        val builder = createProgressNotificationBuilder(fileName, message)
        if (progress != null) builder.setProgress(100, progress.coerceIn(0, 100), false)
        else builder.setProgress(0, 0, true)
        try {
            setForeground(getForegroundInfoCompat(builder.build()))
        } catch (_: Exception) {
            notificationManager.notify(notificationId, builder.build())
        }
    }

    private fun sendCompletionNotification(outcome: Outcome) {
        val displayTitle = finalBookTitle.ifEmpty { context.getString(R.string.error_default_title) }
        val title = context.getString(
            if (outcome is Outcome.Imported) R.string.result_success_title else R.string.result_failed_title
        )
        val text = when (outcome) {
            is Outcome.Imported -> if (outcome.unreadablePages == 0) {
                context.getString(R.string.result_success_msg_fmt, displayTitle)
            } else {
                context.resources.getQuantityString(
                    R.plurals.result_partial_pages_msg_fmt,
                    outcome.unreadablePages,
                    displayTitle,
                    outcome.unreadablePages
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
