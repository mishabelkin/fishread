package org.read.mobile

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DocumentLifecycleTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val repo = ReaderStorageRepository(app)
    private val source = "https://example.org/News"
    private val paragraph = "The lake was a little deeper after the winter rains, according to the observers."
    private fun article(url: String = source, vararg lines: String): ReaderDocument {
        val blocks = lines.ifEmpty { arrayOf(paragraph) }.map { ReaderBlock(ReaderBlockType.Paragraph, it) }
        return ReaderDocument("Field notes", url, DocumentKind.WEB, 1, blocks.size, 0,
            emptyList(), emptyList(), blocks)
    }

    @Test fun reportingIsReversiblePreservesLinksAndNeverDeletesAnotherParagraph() {
        val url = "$source/feedback"
        val ad = ReaderBlock(ReaderBlockType.Paragraph, "Visit our sponsor", listOf(ReaderLink(0, 5, "$source/ad")))
        val body = ReaderBlock(ReaderBlockType.Paragraph, paragraph, listOf(ReaderLink(4, 8, "$source/lake")))
        val doc = article(url).copy(blocks = listOf(ad, body), summary = summary)
        repo.saveDocumentCache(doc)
        repo.saveHistoryForDocument(doc)
        repo.addDocumentToReadingList(doc)
        repo.addBookmark(doc, 1, 4, null)
        repo.speechCheckpoints(url, doc).save(SpeechPlace(1, 4))
        val hidden = requireNotNull(repo.updateJunkReport(doc, 0, JunkReason.Advertisement))
        assertNull(hidden.summary)
        assertFalse(repo.saveSummary(doc, summary))
        assertNull(repo.updateJunkReport(doc, 1, JunkReason.Other))
        assertNull(repo.updateJunkReport(hidden, 1, JunkReason.Other))
        assertEquals(paragraph, buildDocumentSummarySource(hidden))
        assertEquals(listOf(1), buildSpeechSegments(hidden.displayBlocks).map { it.blockIndex })
        val reopened = ReaderStorageRepository(app)
        assertEquals(hidden, reopened.loadUsableCachedDocumentForSource(url))
        assertEquals(body, hidden.displayBlocks[1])
        assertEquals(1, reopened.bookmarks().single().blockIndex)
        assertEquals(SpeechPlace(1, 4), reopened.speechCheckpoints(url, hidden).read())
        assertEquals(paragraph, reopened.readingListEntries().single().summary)
        val fresh = article(url, "New introduction.", ad.text, paragraph)
        val refreshed = reopened.saveDocumentCache(fresh)
        assertEquals(mapOf(1 to JunkReason.Advertisement), refreshed.junkReports)
        val reverted = reopened.saveDocumentCache(doc.copy(summary = null))
        val restored = requireNotNull(reopened.updateJunkReport(reverted, 0, null))
        assertEquals(doc.blocks, restored.displayBlocks)
        assertEquals(doc.revision, restored.revision)
        assertTrue(restored.junkReports.isEmpty())
        assertEquals(restored, reopened.loadUsableCachedDocumentForSource(url))
    }

    @Test fun smartRewindReopensAtExactWordUntilPlayAndConsumesPauseOnlyOnce() {
        val line = "The first sentence. Another sentence with important details."
        val doc = article("$source/rewind", paragraph, line)
        val offset = line.indexOf("important")
        val store = ReaderPlaybackStore
        store.loadDocument(doc, repo)
        store.setCurrentBlockAndOffset(1, offset)
        store.markPaused(1_000L)
        store.loadDocument(article("$source/unrelated"), repo)
        store.loadDocument(doc, ReaderStorageRepository(app))
        assertEquals(offset, store.currentPlaybackOffsetInBlock())
        store.resumeAfterPause(true, 6_000L)
        assertEquals(line.indexOf("Another"), store.currentPlaybackOffsetInBlock())
        assertNull(repo.speechCheckpoints(doc.sourceLabel, doc).readCheckpoint()?.pausedAtMs)
        store.resumeAfterPause(true, 9_000_000L)
        assertEquals(line.indexOf("Another"), store.currentPlaybackOffsetInBlock())
        store.markPaused(9_000_000L)
        store.resumeAfterPause(true, 16_200_000L)
        assertEquals(1, store.currentBlockIndex())
        assertEquals(0, store.currentPlaybackOffsetInBlock())
    }

    @Test fun shortPauseExplicitSeekAndOptOutKeepTheChosenWord() {
        val store = ReaderPlaybackStore
        val doc = article("$source/manual", paragraph)
        store.loadDocument(doc, repo)
        store.setCurrentBlockAndOffset(0, 11)
        store.markPaused(1_000L)
        store.resumeAfterPause(true, 5_999L)
        assertEquals(11, store.currentPlaybackOffsetInBlock())
        store.markPaused(7_000L)
        store.resumeAfterPause(false, 10_000_000L)
        assertEquals(11, store.currentPlaybackOffsetInBlock())
        store.markPaused(10_000_000L)
        store.setCurrentBlockAndOffset(0, 17)
        store.loadDocument(article("$source/switch"), repo)
        store.loadDocument(doc, repo)
        store.resumeAfterPause(true, 25_000_000L)
        assertEquals(17, store.currentPlaybackOffsetInBlock())
    }

    @Test fun sentenceRewindCrossesEngineChunkBoundaries() {
        val line = "Opening. " + "A very long clause, ".repeat(30) + "and its ending."
        val store = ReaderPlaybackStore
        store.loadDocument(article("$source/chunks", line), repo)
        store.setCurrentBlockAndOffset(0, line.indexOf("ending"))
        assertTrue(store.currentSegment()!!.startOffset > 300)
        store.markPaused(1L)
        store.resumeAfterPause(true, 7_000L)
        assertEquals(line.indexOf("A very"), store.currentPlaybackOffsetInBlock())
    }

    @Test fun clearCacheOnlyDeletesTemporaryCopiesAndKeepsShortArticlesOffline() {
        val history = article()
        val later = article("read-capture://captured/later")
        val marked = article("$source/bookmark")
        val temporary = article("$source/unused")
        repo.saveDocumentCache(history)
        repo.saveHistoryForDocument(history)
        repo.saveDocumentCache(later)
        repo.addDocumentToReadingList(later)
        repo.saveDocumentCache(marked)
        repo.addBookmark(marked, 0, 0, null)
        repo.saveDocumentCache(temporary)
        val size = repo.cacheSummary()
        assertEquals(1, size.fileCount)
        assertEquals(CacheClearResult(1, size.totalBytes), repo.clearDocumentCache())
        val reopened = ReaderStorageRepository(app)
        for (doc in listOf(history, later, marked)) {
            assertEquals(doc, reopened.loadUsableCachedDocumentForSource(doc.sourceLabel))
        }
        assertNull(reopened.loadUsableCachedDocumentForSource(temporary.sourceLabel))
        assertEquals(0, reopened.cacheSummary().fileCount)
    }

    private val summary = ReaderSummary("local", 1, sourceSignature = "v1", text = "Original summary.")

    @Test fun pathsAndPortsRemainDistinctButTrackingDoesNotCreateAnotherArticle() {
        val doc = article()
        repo.saveDocumentCache(doc)
        repo.saveHistoryForDocument(doc)
        repo.saveReadingProgress(source, 0, 18)
        for (other in listOf("https://example.org/news", "https://example.org:8443/News", "$source?id=3")) {
            assertNull(repo.loadUsableCachedDocumentForSource(other))
            assertNull(repo.readingProgressFor(other))
        }
        val alias = "https://EXAMPLE.org:443/News?utm_source=share#read"
        assertEquals(doc, repo.loadUsableCachedDocumentForSource(alias))
        assertEquals(18, repo.readingProgressFor(alias)?.scrollOffset)
    }

    @Test fun unchangedCleanupPreservesASummaryGeneratedAfterJunkWasHidden() {
        val original = article(source, paragraph, "Message from the sponsor.", "Another observation from the field.")
        repo.saveDocumentCache(original)
        val filtered = requireNotNull(repo.updateJunkReport(original, 1, JunkReason.Advertisement))
        assertTrue(repo.saveSummary(filtered, summary))
        val accepted = requireNotNull(repo.savePresentation(filtered, filtered))
        assertEquals(filtered.revision, accepted.revision)
        assertEquals(summary, accepted.summary)
        assertEquals(summary, repo.loadUsableCachedDocumentForSource(source)?.summary)
        assertNull(requireNotNull(repo.updateJunkReport(accepted, 1, null)).summary)
    }

    @Test fun staleJobsCannotOverwriteOrResurrectAnArticle() {
        val original = article()
        val changed = article(source, "A correction to the original article.")
        repo.saveDocumentCache(original)
        val worker = ReaderStorageRepository(app)
        repo.saveDocumentCache(changed)
        assertFalse(worker.saveSummary(original, summary))
        assertNull(worker.savePresentation(original, original))
        assertEquals(changed, repo.loadUsableCachedDocumentForSource(source))
        repo.clearDocumentCache()
        assertFalse(worker.saveSummary(changed, summary))
        assertNull(repo.loadUsableCachedDocumentForSource(source))
    }

    @Test fun recaptureRetainsLinksAndSummaryOnlyForTheSameText() {
        val doc = article()
        val linked = doc.copy(blocks = listOf(doc.blocks.single().copy(links = listOf(ReaderLink(4, 8, "$source/lake")))))
        repo.saveDocumentCache(linked)
        assertTrue(repo.saveSummary(linked, summary))
        assertEquals(linked.copy(summary = summary), repo.saveDocumentCache(doc))
        val revised = repo.saveDocumentCache(article(source, "The original observations were revised."))
        assertNotEquals(doc.revision, revised.revision)
        assertNull(revised.summary)
        assertTrue(revised.blocks.single().links.isEmpty())
    }

    @Test fun clearTruncationDoesNotReplaceACompleteArticle() {
        val full = article(source, *Array(14) { "Day $it. $paragraph" })
        repo.saveDocumentCache(full)
        assertEquals(full, repo.saveDocumentCache(article()))
        assertEquals(full, repo.loadUsableCachedDocumentForSource(source))
        val changed = article(source, *Array(12) { "Updated day $it. $paragraph" })
        assertEquals(changed, repo.saveDocumentCache(changed))
    }

    @Test fun changingTheTextButNotTheUrlRebuildsSpeechOnlyOnce() {
        val doc = article("$source/tts", "First draft.")
        ReaderPlaybackStore.loadDocument(doc, repo)
        val session = ReaderPlaybackStore.uiState.value.playbackSession
        ReaderPlaybackStore.loadDocument(doc.copy(summary = summary), repo)
        assertEquals(session, ReaderPlaybackStore.uiState.value.playbackSession)
        assertEquals("First draft.", ReaderPlaybackStore.currentPlaybackText())
        ReaderPlaybackStore.loadDocument(article(doc.sourceLabel, "Revised draft."), repo)
        assertNotEquals(session, ReaderPlaybackStore.uiState.value.playbackSession)
        assertEquals("Revised draft.", ReaderPlaybackStore.currentPlaybackText())
    }

    @Test fun revisedArticleResumesViewportAndSpokenWordAtTheirSeparateLocations() {
        val spoken = "A longer description of the research vessel sailing across the lake in early spring."
        val offset = spoken.indexOf("research")
        val old = article("$source/resume", paragraph, spoken)
        repo.saveReadingProgress(old.sourceLabel, 0, 41, false, old)
        ReaderPlaybackStore.loadDocument(old, repo)
        ReaderPlaybackStore.setCurrentBlockAndOffset(1, offset)
        val insert = "During the second visit, "
        val revised = article(old.sourceLabel, "A newly inserted opening paragraph.", paragraph, insert + spoken)
        val restarted = ReaderStorageRepository(app)
        ReaderPlaybackStore.loadDocument(revised, restarted)
        assertEquals(ReadingProgress(1, 41), restarted.readingProgressFor(revised.sourceLabel, revised))
        assertEquals(2, ReaderPlaybackStore.currentBlockIndex())
        assertEquals(offset + insert.length, ReaderPlaybackStore.currentPlaybackOffsetInBlock())
        assertTrue(ReaderPlaybackStore.currentPlaybackText()!!.startsWith("research"))
    }

    @Test fun headerAndAmbiguousAnchorsDoNotJumpToAnArbitraryMatch() {
        val old = article("$source/repeated", "Introduction.", paragraph)
        val revised = article(old.sourceLabel, paragraph, "Fallback stays here.", paragraph)
        repo.saveReadingProgress(old.sourceLabel, 1, 29, false, old)
        assertEquals(ReadingProgress(1, 29), repo.readingProgressFor(old.sourceLabel, revised))
        repo.saveReadingProgress(old.sourceLabel, 0, 15, true, old)
        assertEquals(ReadingProgress(0, 15, true), repo.readingProgressFor(old.sourceLabel, revised))
        repo.speechCheckpoints(old.sourceLabel, old).save(SpeechPlace(1, 40))
        assertEquals(SpeechPlace(0, 4), repo.speechCheckpoints(old.sourceLabel, article(old.sourceLabel, "Gone.")).read())
    }

    @Test fun firstRefreshUpgradesLegacyPositionsAndMovesTheBookmark() {
        val doc = article(source, "First paragraph of this report.", paragraph)
        repo.saveDocumentCache(doc)
        repo.addBookmark(doc, 1, 12, null)
        repo.saveReadingProgress(source, 1, 17)
        repo.speechCheckpoints(source).save(SpeechPlace(1, 19))
        val changed = article(source, "An added note.", doc.blocks.first().text, paragraph)
        repo.saveDocumentCache(changed)
        val restored = ReaderStorageRepository(app)
        assertEquals(ReadingProgress(2, 17), restored.readingProgressFor(source, changed))
        assertEquals(SpeechPlace(2, 19), restored.speechCheckpoints(source, changed).read())
        assertEquals(2, restored.loadInitialState().bookmarks.single().blockIndex)
    }
}
