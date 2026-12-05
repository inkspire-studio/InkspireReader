package com.inkspire.ebookreader.worker.cbz

import java.net.URLDecoder

/** One chapter of a comic. A null [title] means the pages sit at the archive's root, so the book's title names them. */
internal data class ComicChapter(val title: String?, val pages: List<ComicPage>)

/** One page image: [entry] is the archive entry as listed, used to read it back; [path] is that entry decoded. */
internal data class ComicPage(val entry: String, val path: String)

/**
 * Decides which chapters a comic archive becomes, from nothing but its entry names.
 *
 * Each folder that holds images is a chapter, named by its path below the folder every page shares, so `Vol 1/Ch 1` and
 * `Vol 2/Ch 1` stay apart. Folders and pages are both in natural order, since archives rarely pad their numbers and
 * `page10` must not come before `page2`. Entries a Mac or a hidden file left behind are not pages.
 */
internal object ComicPagePlanner {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")

    fun plan(entries: List<String>): List<ComicChapter> {
        val pages = entries
            .map { ComicPage(entry = it, path = decode(it).trim('/')) }
            .filter { isPage(it.path) }
            .distinctBy { it.path }
        if (pages.isEmpty()) return emptyList()

        val byFolder = pages.groupBy { it.path.substringBeforeLast('/', "") }
        val shared = sharedPrefix(byFolder.keys.map(::segments))
        return byFolder.entries
            .sortedWith { a, b -> NaturalOrder.comparePaths(a.key, b.key) }
            .map { (folder, folderPages) ->
                val title = segments(folder).drop(shared.size).joinToString(" / ").takeIf { it.isNotEmpty() }
                ComicChapter(title, folderPages.sortedWith { a, b -> NaturalOrder.comparePaths(a.path, b.path) })
            }
    }

    private fun isPage(path: String): Boolean {
        val parts = segments(path)
        if (parts.isEmpty()) return false
        if (parts.any { it.startsWith(".") || it.equals("__MACOSX", ignoreCase = true) }) return false
        return parts.last().substringAfterLast('.', "").lowercase() in imageExtensions
    }

    /**
     * The folders every chapter sits under. When only one folder holds images, all of it is shared, which leaves the one
     * chapter untitled. When the root itself holds images, nothing is shared.
     */
    private fun sharedPrefix(folders: List<List<String>>): List<String> {
        val first = folders.first()
        var length = first.size
        folders.drop(1).forEach { other ->
            length = minOf(length, other.size)
            while (length > 0 && first.subList(0, length) != other.subList(0, length)) length--
        }
        return first.subList(0, length)
    }

    private fun segments(path: String): List<String> = path.split('/').filter { it.isNotEmpty() }

    /** The `+` is protected because URLDecoder reads it as a space, and in a path it is a plus. */
    private fun decode(text: String): String = try {
        URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        text
    }
}

/** Orders names the way a person counts: runs of digits compare as numbers, everything else ignoring case. */
internal object NaturalOrder {
    private val chunk = Regex("""\d+|\D+""")

    /** Compares folder by folder, so that every page of `ch2` comes before any of `ch10`. */
    fun comparePaths(a: String, b: String): Int {
        val left = a.split('/')
        val right = b.split('/')
        for (i in 0 until minOf(left.size, right.size)) {
            val result = compareNames(left[i], right[i])
            if (result != 0) return result
        }
        return left.size.compareTo(right.size)
    }

    fun compareNames(a: String, b: String): Int {
        val left = chunk.findAll(a).map { it.value }.toList()
        val right = chunk.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(left.size, right.size)) {
            val x = left[i]
            val y = right[i]
            val result = if (x[0].isDigit() && y[0].isDigit()) compareNumbers(x, y) else x.compareTo(y, ignoreCase = true)
            if (result != 0) return result
        }
        return left.size.compareTo(right.size).takeIf { it != 0 } ?: a.compareTo(b)
    }

    /** Compares digit runs of any length without overflow: `007` and `7` are equal here, and the caller breaks the tie. */
    private fun compareNumbers(x: String, y: String): Int {
        val a = x.trimStart('0')
        val b = y.trimStart('0')
        return if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)
    }
}
