package org.read.mobile

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce

@OptIn(FlowPreview::class)
@Composable
internal fun rememberArticleListState(
    document: ReaderDocument,
    read: (String) -> ReadingProgress?,
    save: (String, ReadingProgress) -> Unit
): LazyListState {
    val source = document.sourceLabel
    val session = remember(source, document.opening.firstBodyIndex, document.bodyBlocks.size) {
        ArticleViewport(document, read(source)) { save(source, it) }
    }
    val state = session.state
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(session, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) session.flush()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session.flush()
        }
    }
    LaunchedEffect(session) {
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .debounce(200L).collect { session.flush() }
    }
    return state
}

// Only this document's list ever owns this state. History, copy mode and loading
// layouts cannot clamp a saved article position or write back their own scroll.
private class ArticleViewport(
    private val document: ReaderDocument,
    initial: ReadingProgress?,
    private val save: (ReadingProgress) -> Unit
) {
    private var last = initial ?: ReadingProgress(0, 0, atHeader = true)
    val state = LazyListState(
        if (initial == null || initial.atHeader) 0 else documentListIndexForBlock(document, initial.blockIndex),
        initial?.scrollOffset?.coerceAtLeast(0) ?: 0
    )

    fun flush() {
        // Disposal can run after the lazy layout detaches. Its measured item
        // count is no longer authoritative; the document-owned scroll state is.
        val index = state.firstVisibleItemIndex
        val offset = state.firstVisibleItemScrollOffset
        val progress = if (index == 0) ReadingProgress(0, offset, atHeader = true)
            else ReadingProgress(documentBlockForListIndex(document, index) ?: return, offset)
        if (progress != last) {
            save(progress)
            last = progress
        }
    }
}
