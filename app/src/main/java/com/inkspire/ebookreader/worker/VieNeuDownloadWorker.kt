package com.inkspire.ebookreader.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.inkspire.ebookreader.R
import com.inkspire.ebookreader.tts.vieneu.VieNeuModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Downloads the VieNeu-TTS files listed in [VieNeuModel], about 273 MB, as a foreground job with a progress notification.
 *
 * Each file goes to a `.part` file first, is checked against its SHA-256, and only then takes its real name, so a file in
 * place is always complete and [VieNeuModel.isInstalled] can go by size. A broken download resumes where it stopped, and a
 * file already in place is not fetched again.
 */
class VieNeuDownloadWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        createChannel()
        setForeground(foregroundInfo(progressNotification(0)))
        val directory = VieNeuModel.directory(context).apply { mkdirs() }
        val ok = try {
            var done = 0L
            for (file in VieNeuModel.files) {
                val target = File(directory, file.name)
                if (target.length() != file.bytes) download(file, target) { bytes -> report(done + bytes) }
                done += file.bytes
                report(done)
            }
            true
        } catch (e: IOException) {
            e.printStackTrace()
            false
        }
        notify(ok)
        if (ok) Result.success() else Result.failure()
    }

    /** Fetches [file] into [target] through a `.part` file, calling [onBytes] with the bytes of it so far. */
    private suspend fun download(file: VieNeuModel.ModelFile, target: File, onBytes: suspend (Long) -> Unit) {
        val part = File(target.parentFile, "${target.name}.part")
        if (part.length() > file.bytes) part.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        if (part.exists()) part.inputStream().use { input -> digestAll(input, digest) }

        if (part.length() < file.bytes) {
            val connection = (URL(file.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                if (part.length() > 0) setRequestProperty("Range", "bytes=${part.length()}-")
            }
            try {
                val code = connection.responseCode
                val append = code == HttpURLConnection.HTTP_PARTIAL
                if (code != HttpURLConnection.HTTP_OK && !append) throw IOException("HTTP $code for ${file.url}")
                if (!append) {
                    digest.reset()
                    part.delete()
                }
                connection.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var written = part.length()
                        var reported = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            written += count
                            if (written - reported >= REPORT_EVERY_BYTES) {
                                reported = written
                                onBytes(written)
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        }

        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (part.length() != file.bytes || hash != file.sha256) {
            part.delete()
            throw IOException("${file.name} did not download intact")
        }
        if (!part.renameTo(target)) throw IOException("cannot move ${file.name} into place")
    }

    private fun digestAll(input: java.io.InputStream, digest: MessageDigest) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }

    private suspend fun report(bytes: Long) {
        setProgress(workDataOf(KEY_BYTES to bytes, KEY_TOTAL to VieNeuModel.totalBytes))
        runCatching { setForeground(foregroundInfo(progressNotification(bytes))) }
    }

    private fun progressNotification(bytes: Long): Notification {
        val percent = (bytes * 100 / VieNeuModel.totalBytes).toInt()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.notification_vieneu_downloading))
            .setContentText(
                context.getString(
                    R.string.notification_vieneu_progress_fmt,
                    (bytes / MEGABYTE).toInt(),
                    (VieNeuModel.totalBytes / MEGABYTE).toInt()
                )
            )
            .setProgress(100, percent, false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun notify(ok: Boolean) {
        val text = context.getString(if (ok) R.string.result_vieneu_ready else R.string.result_vieneu_failed)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(COMPLETION_NOTIFICATION_ID, notification)
    }

    private fun createChannel() {
        if (notificationManager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, context.getString(R.string.channel_voice_download_name), NotificationManager.IMPORTANCE_LOW
        ).apply { setSound(null, null) }
        notificationManager.createNotificationChannel(channel)
    }

    private fun foregroundInfo(notification: Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(PROGRESS_NOTIFICATION_ID, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(PROGRESS_NOTIFICATION_ID, notification)
        }

    companion object {
        /** Unique work name, so a second request joins the running download instead of starting another. */
        const val WORK_NAME = "vieneu-download"
        const val KEY_BYTES = "bytes"
        const val KEY_TOTAL = "total"

        private const val CHANNEL_ID = "voice_download"
        private const val PROGRESS_NOTIFICATION_ID = 0x7A1E
        private const val COMPLETION_NOTIFICATION_ID = 0x7A1F
        private const val TIMEOUT_MS = 30_000
        private const val BUFFER_BYTES = 64 * 1024
        private const val REPORT_EVERY_BYTES = 2L * 1024 * 1024
        private const val MEGABYTE = 1024L * 1024

        /** Starts the download, or leaves the one already running alone. */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<VieNeuDownloadWorker>().build()
            )
        }
    }
}
