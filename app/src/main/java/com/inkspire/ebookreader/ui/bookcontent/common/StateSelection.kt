package com.inkspire.ebookreader.ui.bookcontent.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Collects the part of a ViewModel's state that [select] picks, so that the composable reading it recomposes only when that
 * part changes.
 *
 * In the reader this replaces `derivedStateOf` over a whole state. A derived state's change is checked only when its own
 * scope is recomposed on its own: when a parent recomposes and passes through, a pending derived change counts as real even
 * if the value is the same. The reader's states change on every paragraph scrolled past and every chapter turned, so derived
 * states over them had every page and the reader's root recompose on each of those.
 *
 * A new [select] (a lambda capturing different values) starts a new collection.
 */
@Composable
fun <T, R> StateFlow<T>.collectSelectedAsState(select: (T) -> R): State<R> {
    val selected = remember(this, select) { map(select).distinctUntilChanged() }
    return selected.collectAsStateWithLifecycle(initialValue = select(value))
}
