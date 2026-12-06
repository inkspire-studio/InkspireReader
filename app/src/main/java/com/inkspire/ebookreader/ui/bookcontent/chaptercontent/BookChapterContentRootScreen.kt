package com.inkspire.ebookreader.ui.bookcontent.chaptercontent

import android.annotation.SuppressLint
import android.os.Build
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.magnifier
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkspire.ebookreader.common.UiState
import com.inkspire.ebookreader.common.isSuccess
import com.inkspire.ebookreader.domain.model.Book
import com.inkspire.ebookreader.ui.bookcontent.bottombar.BookContentBottomBar
import com.inkspire.ebookreader.ui.bookcontent.common.LocalAutoScrollViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalChapterContentViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalDataViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalDrawerViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalSettingViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalStylingViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.LocalTTSViewModel
import com.inkspire.ebookreader.ui.bookcontent.common.collectSelectedAsState
import com.inkspire.ebookreader.ui.bookcontent.composable.CustomFab
import com.inkspire.ebookreader.ui.bookcontent.composable.KeepScreenOn
import com.inkspire.ebookreader.ui.bookcontent.root.BookContentDataAction
import com.inkspire.ebookreader.ui.bookcontent.topbar.BookContentTopBar
import com.inkspire.ebookreader.ui.bookcontent.tts.TTSAction
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun BookChapterContentRootScreen(
    bookInfoProvider: () -> Book,
) {
    val drawerVM = LocalDrawerViewModel.current
    val dataVM = LocalDataViewModel.current
    val stylingVM = LocalStylingViewModel.current
    val settingVM = LocalSettingViewModel.current
    val autoScrollVM = LocalAutoScrollViewModel.current
    val chapterContentVM = LocalChapterContentViewModel.current
    val ttsVM = LocalTTSViewModel.current

    val drawerState by drawerVM.state.collectAsStateWithLifecycle()
    val stylingState by stylingVM.state.collectAsStateWithLifecycle()
    val settingState by settingVM.state.collectAsStateWithLifecycle()
    val autoScrollState by autoScrollVM.state.collectAsStateWithLifecycle()
    // Read in composition only in parts, through collectSelectedAsState: the whole state changes whenever a paragraph scrolls
    // into view, and reading it here would recompose the whole reader for it. The bars read it through providers.
    val bookChapterContentState by chapterContentVM.state.collectAsStateWithLifecycle()
    val enableUndoButton by chapterContentVM.state.collectSelectedAsState { it.enableUndoButton }
    val enablePagerScroll by chapterContentVM.state.collectSelectedAsState { it.enablePagerScroll }
    val isTTSActivated by ttsVM.state.collectSelectedAsState { it.isActivated }
    val tableOfContentState by dataVM.state.collectSelectedAsState { it.tableOfContentState }

    val pagerState = rememberPagerState(
        initialPage = remember { chapterContentVM.state.value.currentChapterIndex },
        pageCount = { bookInfoProvider().totalChapter }
    )
    val lazyListStates = remember { mutableStateMapOf<Int, LazyListState>() }
    val hazeState = rememberHazeState()
    val hazeEnableProvider = { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !drawerState.visibility && !drawerState.isAnimating }
    val tableOfContents = remember(tableOfContentState) {
        if (tableOfContentState.isSuccess) {
            (tableOfContentState as UiState.Success).data()
        } else {
            emptyList()
        }
    }
    var pendingScroll by remember {
        mutableStateOf<Pair<Int, Int>?>(null)
    }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            dataVM.onAction(BookContentDataAction.KeepChaptersAround(page))
        }
    }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .drop(1)
            .collect { page ->
                dataVM.onAction(BookContentDataAction.UpdateRecentChapterToDB(page))
            }
    }

    // Followed off composition: the target page is derived from the scroll offset, which changes on every frame of a swipe.
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.targetPage }.collect { targetPage ->
            if (ttsVM.state.value.chapterIndex != targetPage) {
                ttsVM.onAction(TTSAction.UpdateCurrentChapterData(
                    targetPage,
                    chapterContentVM.state.value.currentChapterIndex
                ))
            }
            chapterContentVM.onAction(BookChapterContentAction.UpdateCurrentChapterIndex(targetPage))
            chapterContentVM.onAction(BookChapterContentAction.SetActiveSelectionIndex(null))
        }
    }

    LaunchedEffect(Unit) {
        chapterContentVM.event.collectLatest { event ->
            when (event) {
                is BookChapterContentEvent.ScrollToChapter -> {
                    pagerState.scrollToPage(event.page)
                }
                is BookChapterContentEvent.ScrollToParagraph -> {
                    pendingScroll = event.page to event.paragraphIndex
                    pagerState.animateScrollToPage(event.page)
                }
                is BookChapterContentEvent.AnimatedScrollToChapter -> {
                    pagerState.animateScrollToPage(event.page)
                }
            }
        }
    }

    // Collected rather than read in composition, so a chapter turn does not recompose the reader.
    LaunchedEffect(pagerState) {
        ttsVM.state.map { it.chapterIndex }.distinctUntilChanged().collectLatest { ttsChapterIndex ->
            if (ttsChapterIndex != -1 && ttsChapterIndex != pagerState.currentPage) {
                pagerState.animateScrollToPage(ttsChapterIndex)
            }
        }
    }

    // The current page is waited for here rather than read in composition, where every page turn would recompose the reader.
    LaunchedEffect(pendingScroll) {
        val (page, paragraphIndex) = pendingScroll ?: return@LaunchedEffect
        snapshotFlow { pagerState.currentPage }.first { it == page }

        val listState = snapshotFlow { lazyListStates[page] }.filterNotNull().first()

        snapshotFlow { listState.layoutInfo.totalItemsCount }
            .first { it > 0 }

        listState.animateScrollToItem(paragraphIndex)
        pendingScroll = null
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            BookContentTopBar(
                hazeState = hazeState,
                hazeEnableProvider = hazeEnableProvider,
                currentChapterIndexProvider = { bookChapterContentState.currentChapterIndex }
            )
        },
        bottomBar = {
            BookContentBottomBar(
                hazeState = hazeState,
                hazeEnableProvider = hazeEnableProvider,
                bookInfoProvider = bookInfoProvider,
                chapterTitleProvider = { tableOfContents.getOrNull(bookChapterContentState.currentChapterIndex)?.title ?: "" },
                firstVisibleIndexProvider = { bookChapterContentState.firstVisibleItemIndex }
            )
        },
        floatingActionButton = {
            if (enableUndoButton) {
                CustomFab(
                    stylingState = stylingState,
                    onFabClick = {
                        chapterContentVM.onAction(BookChapterContentAction.UpdateEnableUndoButton(false))
                    }
                )
            }
        },
        containerColor = Color.Transparent,
        content = {
            if (!settingState.readerSettings.keepScreenOn) {
                if (autoScrollState.isActivated)
                    KeepScreenOn(true)
                else
                    KeepScreenOn(false)
            } else {
                KeepScreenOn(true)
            }
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(hazeState)
                    .magnifier(
                        sourceCenter = { bookChapterContentState.globalMagnifierCenter },
                        zoom = 1.2f,
                        size = DpSize(
                            width = stylingState.stylePreferences.fontSize.dp * 4,
                            height = (stylingState.stylePreferences.fontSize * 2).dp
                        ),
                        cornerRadius = 50.dp
                    ),
                color = stylingState.stylePreferences.backgroundColor
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = enablePagerScroll && !isTTSActivated,
                    beyondViewportPageCount = 1
                ) { pageIndex ->
                    BookChapterContent(
                        bookInfoProvider = bookInfoProvider,
                        initialParagraphIndex = {
                            // A starting position, read once, so its later changes must not recompose the page.
                            val state = chapterContentVM.state.value
                            if (pageIndex == state.currentChapterIndex) state.firstVisibleItemIndex else 0
                        },
                        isCurrentChapter = { pageIndex == pagerState.currentPage },
                        canBuildContent = {
                            !pagerState.isScrollInProgress ||
                                pagerState.layoutInfo.visiblePagesInfo.any { it.index == pageIndex }
                        },
                        currentChapter = { pageIndex },
                        onListStateLoaded = { loadedState ->
                            lazyListStates[pageIndex] = loadedState
                        },
                        onDispose = {
                            lazyListStates.remove(pageIndex)
                        },
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    )
}