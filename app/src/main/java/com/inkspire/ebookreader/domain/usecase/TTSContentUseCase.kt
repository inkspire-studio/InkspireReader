package com.inkspire.ebookreader.domain.usecase

import com.inkspire.ebookreader.domain.model.Chapter
import com.inkspire.ebookreader.domain.repository.BookRepository
import com.inkspire.ebookreader.domain.repository.ChapterRepository
import com.inkspire.ebookreader.domain.repository.HiddenTextRepository
import com.inkspire.ebookreader.util.TextFilterTransformer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

class TTSContentUseCase(
    private val chapterRepository: ChapterRepository,
    private val bookRepository: BookRepository,
    private val hiddenTextRepository: HiddenTextRepository
) {
    /**
     * The chapter with the user's hidden texts removed, as the reader shows it, emitted again whenever it is edited or the
     * hidden texts change, so reading aloud follows both.
     */
    fun getChapterContentFlow(bookId: String, chapterIndex: Int): Flow<Chapter?> = combine(
        chapterRepository.getChapterContentFlow(bookId, chapterIndex),
        hiddenTextRepository.getHiddenTextsFlow()
    ) { chapter, hiddenTexts ->
        val textsToHide = hiddenTexts.map { it.textToHide }
        chapter?.copy(
            content = chapter.content.map { TextFilterTransformer.applyFilters(it, emptyList(), textsToHide).displayText }
        )
    }

    suspend fun saveBookInfoChapterIndex(bookId: String, chapterIndex: Int) = bookRepository.saveBookInfoChapterIndex(bookId, chapterIndex)
    suspend fun saveBookInfoParagraphIndex(bookId: String, paragraphIndex: Int) = bookRepository.saveBookInfoParagraphIndex(bookId, paragraphIndex)
}