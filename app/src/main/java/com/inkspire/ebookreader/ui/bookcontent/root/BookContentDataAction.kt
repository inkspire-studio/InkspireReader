package com.inkspire.ebookreader.ui.bookcontent.root

import com.inkspire.ebookreader.domain.model.HighlightToInsert

sealed interface BookContentDataAction {
    data class LoadChapter(val index: Int) : BookContentDataAction

    /**
     * Loads the chapters around [index], the page the reader has settled on, and releases those far from it. Loading them
     * before their pages are composed lets the pager build those pages ahead, between frames, instead of in the middle of a
     * swipe once their text arrives.
     */
    data class KeepChaptersAround(val index: Int) : BookContentDataAction

    data class UpdateRecentChapterToDB(val chapterIndex: Int) : BookContentDataAction
    data class UpdateRecentParagraphToDB(val paragraphIndex: Int) : BookContentDataAction
    data class AddHighlightForParagraph(val highlightInfo: HighlightToInsert) : BookContentDataAction
    data class DeleteHighlightRange(val tocId: Int, val paragraphIndex: Int, val start: Int, val end: Int) : BookContentDataAction
    data class EditParagraphContent(
        val tocId: Int,
        val paragraphIndex: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
        val replacementText: String
    ) : BookContentDataAction
    data class AddHiddenText(val text: String) : BookContentDataAction
    data class Find(val query: String, val isCaseSensitive: Boolean) : BookContentDataAction
    data class FindAndReplace(val find: String, val replace: String, val isCaseSensitive: Boolean) : BookContentDataAction
    data object LoadAllHighlights : BookContentDataAction
}