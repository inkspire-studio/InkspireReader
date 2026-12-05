package com.inkspire.ebookreader.worker.pdf

/**
 * Picks a PDF's title. The title in its metadata wins unless it is the kind a converter writes on its own, such as
 * "Microsoft Word - Document1" or a file name, which would give unrelated files the same title.
 */
internal object PdfBookTitle {
    private val generated = listOf(
        Regex("""^Microsoft (Word|PowerPoint|Excel) - """, RegexOption.IGNORE_CASE),
        Regex("""\.(docx?|odt|rtf|txt|pptx?|xlsx?|pdf|tex|indd|html?)$""", RegexOption.IGNORE_CASE),
        Regex("""^(untitled|document\d*|title|unknown)$""", RegexOption.IGNORE_CASE),
    )

    fun choose(metadataTitle: String?, fileName: String): String {
        val title = metadataTitle?.trim()?.takeIf { it.isNotEmpty() }
        return if (title == null || generated.any { it.containsMatchIn(title) }) fileName.substringBeforeLast('.') else title
    }
}
