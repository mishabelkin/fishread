package org.read.mobile

import android.os.Looper
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
class ReaderPositionResumeTest {
    private fun article(id: String): ReaderDocument {
        val blocks = List(32) { ReaderBlock(ReaderBlockType.Paragraph, "First sentence in paragraph $it. Another sentence follows here.") }
        return ReaderDocument("Article $id", "https://example.org/$id", DocumentKind.WEB, 1, 32, 0,
            emptyList(), emptyList(), blocks)
    }

    @Test fun quickHistorySwitchAndActivityStopFlushTheCorrectArticle() {
        val repo = ReaderStorageRepository(RuntimeEnvironment.getApplication())
        val a = article("screen-a")
        val b = article("screen-b")
        val active = mutableStateOf<ReaderDocument?>(a)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        lateinit var state: LazyListState
        try {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            view.setContent {
                val doc = active.value
                state = if (doc != null) rememberArticleListState(doc, repo::readingProgressFor) { source, p ->
                    repo.saveReadingProgress(source, p.blockIndex, p.scrollOffset, p.atHeader)
                } else rememberLazyListState()
                LazyColumn(state = state) {
                    items(if (doc == null) 1 else 1 + doc.bodyBlocks.size) { Spacer(Modifier.height(130.dp)) }
                }
            }
            fun frame() {
                shadowOf(Looper.getMainLooper()).idleFor(24, TimeUnit.MILLISECONDS)
                view.measure(MeasureSpec.makeMeasureSpec(320, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(360, MeasureSpec.EXACTLY))
                view.layout(0, 0, 320, 360)
            }
            frame()
            state.requestScrollToItem(12, 61)
            frame()
            active.value = null // A one-item History list must not clamp A's scroll.
            frame()
            assertEquals(ReadingProgress(11, 61), repo.readingProgressFor(a.sourceLabel))
            active.value = b
            frame()
            assertEquals(0, state.firstVisibleItemIndex)
            state.requestScrollToItem(5, 27)
            frame()
            assertEquals(5, state.firstVisibleItemIndex)
            assertEquals(27, state.firstVisibleItemScrollOffset)
            active.value = a
            frame()
            assertEquals(12, state.firstVisibleItemIndex)
            assertEquals(61, state.firstVisibleItemScrollOffset)
            assertEquals(ReadingProgress(4, 27), repo.readingProgressFor(b.sourceLabel))
            state.requestScrollToItem(0, 18)
            frame()
            controller.pause().stop()
            assertEquals(ReadingProgress(0, 18, atHeader = true), repo.readingProgressFor(a.sourceLabel))
        } finally {
            controller.destroy()
        }
    }

    @Test fun railUsesReplacementListAfterCopyModeAndRevision() {
        val original = article("rail")
        val revised = original.copy(blocks = original.blocks.drop(1))
        val active = mutableStateOf<ReaderDocument?>(original)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        lateinit var state: LazyListState
        try {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            view.setContent {
                val doc = active.value
                state = if (doc == null) rememberLazyListState()
                    else rememberArticleListState(doc, { null }) { _, _ -> }
                LazyColumn(state = state) {
                    items(1 + (doc?.bodyBlocks?.size ?: 0)) { Spacer(Modifier.height(130.dp)) }
                }
            }
            fun frame() {
                shadowOf(Looper.getMainLooper()).idleFor(24, TimeUnit.MILLISECONDS)
                view.measure(MeasureSpec.makeMeasureSpec(320, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(360, MeasureSpec.EXACTLY))
                view.layout(0, 0, 320, 360)
            }
            frame()
            for (doc in listOf(null, original, revised)) {
                active.value = doc
                frame()
                if (doc == null) continue
                state.scrubArticle(doc, 0.5f)
                frame()
                assertEquals(if (doc === original) 17 else 16, state.firstVisibleItemIndex)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun historyRestoresTheSpokenWordIndependentlyOfTheViewport() {
        val repo = ReaderStorageRepository(RuntimeEnvironment.getApplication())
        val a = article("audio-a")
        val b = article("audio-b")
        repo.saveReadingProgress(a.sourceLabel, 12, 37)
        ReaderPlaybackStore.loadDocument(a, repo)
        assertEquals(12, ReaderPlaybackStore.currentBlockIndex()) // First listen after silent reading.
        val offset = a.blocks[6].text.indexOf("Another") + "Another ".length
        ReaderPlaybackStore.setCurrentBlockAndOffset(6, offset)
        ReaderPlaybackStore.setSpeaking(true)
        val segment = requireNotNull(ReaderPlaybackStore.currentSegment())
        ReaderPlaybackStore.markRange(offset - segment.startOffset + 2, offset - segment.startOffset + 5)
        ReaderPlaybackStore.setSpeaking(false)
        assertEquals(SpeechPlace(6, offset + 2), repo.speechCheckpoints(a.sourceLabel).read())
        ReaderPlaybackStore.loadDocument(b, repo)
        assertEquals(0, ReaderPlaybackStore.currentBlockIndex())
        ReaderPlaybackStore.setCurrentBlockAndOffset(2, 4)
        val restored = ReaderStorageRepository(RuntimeEnvironment.getApplication())
        ReaderPlaybackStore.loadDocument(a, restored)
        assertEquals(6, ReaderPlaybackStore.currentBlockIndex())
        assertEquals(offset + 2, ReaderPlaybackStore.currentPlaybackOffsetInBlock())
        assertEquals(0, ReaderPlaybackStore.uiState.value.manualNavigationVersion)
        assertFalse(ReaderPlaybackStore.uiState.value.isSpeaking)
        assertEquals(ReadingProgress(12, 37), restored.readingProgressFor(a.sourceLabel))
        assertEquals(SpeechPlace(2, 4), restored.speechCheckpoints(b.sourceLabel).read())
    }
}
