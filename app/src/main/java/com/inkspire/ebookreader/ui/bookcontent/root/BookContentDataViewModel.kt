package com.inkspire.ebookreader.ui.bookcontent.root

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkspire.ebookreader.common.UiState
import com.inkspire.ebookreader.domain.model.Book
import com.inkspire.ebookreader.domain.model.Chapter
import com.inkspire.ebookreader.domain.usecase.BookContentUseCase
import com.inkspire.ebookreader.util.HighlightUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs

class BookContentDataViewModel(
    private val bookId: String,
    private val bookContentUseCase: BookContentUseCase
): ViewModel() {
    companion object {
        private const val KEPT_CHAPTER_DISTANCE = 3
    }

    private val _state = MutableStateFlow(BookContentDataState())
    val state: StateFlow<BookContentDataState> = _state.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = _state.value
    )
    private val _events = MutableSharedFlow<BookContentDataEvent>(
        extraBufferCapacity = 64
    )
    val events: SharedFlow<BookContentDataEvent> = _events.asSharedFlow()

    /** The collector of each chapter in [BookContentDataState.chapterStates], so a chapter is loaded once. */
    private val chapterJobs = mutableMapOf<Int, Job>()

    init {
        bookContentUseCase.getBookAsFlow(bookId)
            .distinctUntilChanged { old, new -> old?.withoutProgress() == new?.withoutProgress() }
            .onStart {
                _state.update { it.copy(bookState = UiState.Loading) }
            }
            .onEach { book ->
                _state.update { it.copy(bookState = if (book == null) UiState.Empty else UiState.Success { book }) }
            }
            .catch { exception ->
                _state.update { it.copy(bookState = UiState.Error(exception)) }
            }
            .launchIn(viewModelScope)

        bookContentUseCase.getTableOfContentAsFlow(bookId)
            .distinctUntilChanged()
            .onStart {
                _state.update { it.copy(tableOfContentState = UiState.Loading) }
            }
            .onEach { tableOfContents ->
                _state.update {
                    it.copy(
                        tableOfContentState = if (tableOfContents.isEmpty()) UiState.Empty else UiState.Success { tableOfContents }
                    )
                }
            }
            .catch { exception ->
                _state.update { it.copy(tableOfContentState = UiState.Error(exception)) }
            }
            .launchIn(viewModelScope)
    }

    /**
     * The book as the reader shows it. Reading progress is saved to the same row on every paragraph scrolled past, and the
     * reader takes its starting position from the row only once, so a progress change must not count as a new book.
     */
    private fun Book.withoutProgress(): Book = copy(currentChapter = 0, currentParagraph = 0, isRecentRead = 0)

    fun onAction(action: BookContentDataAction) {
        when(action) {
            is BookContentDataAction.LoadChapter -> loadChapter(action.index)
            is BookContentDataAction.KeepChaptersAround -> {
                releaseChaptersFarFrom(action.index)
                loadChapter(action.index)
                for (distance in 1..KEPT_CHAPTER_DISTANCE) {
                    loadChapter(action.index + distance)
                    loadChapter(action.index - distance)
                }
            }
            is BookContentDataAction.UpdateRecentChapterToDB -> {
                viewModelScope.launch {
                    bookContentUseCase.saveBookInfoChapterIndex(bookId, action.chapterIndex)
                }
            }
            is BookContentDataAction.UpdateRecentParagraphToDB -> {
                viewModelScope.launch {
                    bookContentUseCase.saveBookInfoParagraphIndex(bookId, action.paragraphIndex)
                }
            }
            is BookContentDataAction.AddHighlightForParagraph -> {
                viewModelScope.launch {
                    val newHighlight = action.highlightInfo

                    val current = bookContentUseCase.getHighlightsForParagraph(
                        bookId, newHighlight.tocId, newHighlight.paragraphIndex
                    )

                    val resultList = HighlightUtil.addHighlight(newHighlight, current)

                    bookContentUseCase.replaceHighlightsForParagraph(
                        bookId, newHighlight.tocId, newHighlight.paragraphIndex, resultList
                    )
                }
            }
            is BookContentDataAction.DeleteHighlightRange -> {

                viewModelScope.launch {
                    val current = bookContentUseCase.getHighlightsForParagraph(
                        bookId, action.tocId, action.paragraphIndex
                    )

                    val resultList = HighlightUtil.removeRange(
                        action.start, action.end, current
                    )

                    bookContentUseCase.replaceHighlightsForParagraph(
                        bookId, action.tocId, action.paragraphIndex, resultList
                    )
                }
            }
            is BookContentDataAction.EditParagraphContent ->{
                viewModelScope.launch {
                    bookContentUseCase.updateParagraphContent(
                        bookId = bookId,
                        tocId = action.tocId,
                        paragraphIndex = action.paragraphIndex,
                        visualStart = action.selectionStart,
                        visualEnd = action.selectionEnd,
                        replacementText = action.replacementText
                    )
                }
            }
            is BookContentDataAction.AddHiddenText -> {
                viewModelScope.launch {
                    bookContentUseCase.addHiddenText(action.text)
                }
            }
            is BookContentDataAction.FindAndReplace -> {
                viewModelScope.launch {
                    val result = bookContentUseCase.findAndReplaceInBook(
                        bookId = bookId,
                        find = action.find,
                        replace = action.replace,
                        isCaseSensitive = action.isCaseSensitive
                    )
                    if (result != 0) {
                        _state.update {
                            it.copy(searchResults = emptyList())
                        }
                    }
                    _events.tryEmit(
                        BookContentDataEvent.SendToastAfterFilter(result)
                    )
                }
            }
            is BookContentDataAction.Find -> {
                viewModelScope.launch {
                    val results = bookContentUseCase.searchInBook(bookId, action.query, action.isCaseSensitive)
                    _state.update {
                        it.copy(searchResults = results)
                    }
                }
            }
            is BookContentDataAction.LoadAllHighlights -> {
                viewModelScope.launch {
                    val results = bookContentUseCase.getAllHighlightsInBook(bookId)
                    _state.update {
                        it.copy(allHighlights = results)
                    }
                }
            }
        }
    }

    /** Starts watching the chapter at [index], unless it is already watched or is not in the book. */
    private fun loadChapter(index: Int) {
        val totalChapter = (_state.value.bookState as? UiState.Success)?.data()?.totalChapter ?: Int.MAX_VALUE
        if (index !in 0 until totalChapter) return
        if (chapterJobs[index]?.isActive == true) return
        chapterJobs[index] = bookContentUseCase.getChapterContentFlow(bookId, index)
            .map { chapter ->
                if (chapter == null) UiState.Empty else UiState.Success { chapter }
            }
            // Off the main thread: the chapter is filtered paragraph by paragraph, and chapters load while pages turn.
            .flowOn(Dispatchers.Default)
            .onStart { updateChapterState(index, UiState.Loading) }
            .catch { updateChapterState(index, UiState.Error(it)) }
            .onEach { state -> updateChapterState(index, state) }
            .launchIn(viewModelScope)
    }

    /**
     * Stops watching, and forgets, the chapters more than [KEPT_CHAPTER_DISTANCE] away from [index], the settled page.
     * Mid-swipe the pager composes one page beyond each visible one and prefetches the page after that, so it reaches three
     * pages from the settled one; each asks for its chapter once. Releasing relative to a page's own request instead would
     * drop a chapter whose page is still composed on the other side, and that page would show loading until it left.
     */
    private fun releaseChaptersFarFrom(index: Int) {
        val far = chapterJobs.keys.filter { abs(it - index) > KEPT_CHAPTER_DISTANCE }
        if (far.isEmpty()) return
        far.forEach { chapterJobs.remove(it)?.cancel() }
        _state.update { it.copy(chapterStates = it.chapterStates - far.toSet()) }
    }

    private fun updateChapterState(index: Int, state: UiState<Chapter>) {
        _state.update { currentState ->
            currentState.copy(chapterStates = currentState.chapterStates + (index to state))
        }
    }
}