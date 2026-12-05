package com.inkspire.ebookreader.worker.cbz

import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/**
 * What a comic's `ComicInfo.xml` says about it, the metadata file most comic tools write into the archive.
 *
 * Every field is optional in the format and many files leave most of them empty, so each is null when blank.
 */
internal data class ComicInfo(
    val series: String?,
    val number: String?,
    val volume: String?,
    val issueTitle: String?,
    val writers: List<String>,
    val summary: String?,
) {
    /**
     * The book's title. Issues of one series share their series name, so the series alone would make every issue after
     * the first look already imported: the issue number, or else the volume, goes with it, then the issue's own title.
     */
    val title: String?
        get() {
            val issue = (number ?: volume)?.let { "#$it" }
            val base = listOfNotNull(series, issue).joinToString(" ").takeIf { it.isNotEmpty() }
            return when {
                base == null -> issueTitle
                issueTitle == null || issueTitle.equals(series, ignoreCase = true) -> base
                else -> "$base: $issueTitle"
            }
        }

    companion object {
        /** Reads the file's bytes, or returns null when they are not XML with a `ComicInfo` root. */
        fun parse(bytes: ByteArray): ComicInfo? {
            val document = try {
                Jsoup.parse(bytes.inputStream(), null, "", Parser.xmlParser())
            } catch (_: Exception) {
                return null
            }
            val root = document.children().firstOrNull { it.tagName().equals("ComicInfo", ignoreCase = true) } ?: return null
            fun field(name: String): String? =
                root.children().firstOrNull { it.tagName().equals(name, ignoreCase = true) }
                    ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            return ComicInfo(
                series = field("Series"),
                number = field("Number"),
                volume = field("Volume"),
                issueTitle = field("Title"),
                writers = field("Writer")?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
                summary = field("Summary"),
            )
        }
    }
}
