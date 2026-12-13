package org.read.mobile

import org.junit.Assert.*
import org.junit.Test

class ReaderOpeningTest {
    private fun p(text: String) = ReaderBlock(ReaderBlockType.Paragraph, text)
    private fun h(text: String) = ReaderBlock(ReaderBlockType.Heading, text)
    private fun doc(title: String, vararg blocks: ReaderBlock) = ReaderDocument(
        title, "https://news.example/story", DocumentKind.WEB, 1, 0, 0, emptyList(), emptyList(), blocks.toList())

    @Test fun contentsKeepDisplayIndicesAndExcludeTheTitleHiddenPassagesAndContentsHeading() {
        val article = doc("River survey", h("River survey"), p("We studied the northern valley."),
            h("Table of Contents:"), p("Findings"), h("Findings"), p("The water was low."),
            h("A related story"), h("Findings"), p("The second site was dry."))
            .copy(junkReports = mapOf(6 to JunkReason.Other))
        assertEquals(listOf(ReaderSection(4, "Findings"), ReaderSection(7, "Findings")), article.sections)
        for (section in article.sections) {
            val item = documentListIndexForBlock(article, section.blockIndex)
            assertEquals(section.blockIndex, documentBlockForListIndex(article, item))
        }
        assertTrue(doc("Report", h("Report"), p("Only the body.")).sections.isEmpty())
    }

    @Test fun contentsUseTheVisiblePdfPresentationEvenWithoutAnEmbeddedIndex() {
        val report = doc("Field guide", p("Original unformatted page.")).copy(
            kind = DocumentKind.PDF, presentation = ReaderPresentation("local", 1, blocks = listOf(
                h("Field guide"), p("First page."), h("Maps"), p("Second page."), h("Trails"))))
        assertEquals(listOf(ReaderSection(2, "Maps"), ReaderSection(4, "Trails")), report.sections)
    }

    @Test fun cachedCaptureKeepsHeadlineInPanelAndArticleInSourceOrder() {
        val headline = "Nvidia Tells Partners to Pause Shipments to Southeast Asia"
        val rail = "Nvidia Saga Jensen Huang Returns How It Happened Timeline DC Pushback Streetwise | AI Problems Alice Huang Corporate Culture Founder Mode"
        val deck = p("Partners were told about the decision on Monday.")
        val later = p("The change takes effect in June.")
        val article = doc("Captured text",
            p("Nasdaq Russell 2000 U.S. 10 Yr, 27/32, 4.863% rising"), p(rail), h(headline), deck, later)
        assertEquals(headline, article.opening.headline)
        assertEquals(listOf(deck, later), article.bodyBlocks)
        assertEquals(deck.text + "\n" + later.text, buildDocumentSummarySource(article))
        ReaderPlaybackStore.loadDocument(article)
        assertEquals(deck.text, ReaderPlaybackStore.currentSegmentText())
        assertEquals(3, ReaderPlaybackStore.currentBlockIndex())
        assertNull(documentBlockForListIndex(article, 0))
        assertEquals(0, documentListIndexForBlock(article, 2))
        for (original in 3..4) {
            val listIndex = documentListIndexForBlock(article, original)
            assertEquals(original - 2, listIndex)
            assertEquals(original, documentBlockForListIndex(article, listIndex))
        }
    }

    @Test fun browserTitleAndRepeatedHeadlineCollapseButLaterReferencesAndDeckRemain() {
        val headline = "The City\u2019s New Map"
        val story = doc("The City's New Map | The Daily", p("Skip to main content"), h(headline),
            p("THE CITY'S   NEW MAP"), p("The City's New Map - a title the editors debated."),
            h(headline))
        assertEquals(headline, story.opening.headline)
        assertEquals(story.blocks.takeLast(2), story.bodyBlocks)
    }

    @Test fun noCorroboratedOpeningNeverConsumesAnIntroOrPromotesItToTitle() {
        for (intro in listOf("I remember that morning.", "Before we begin")) {
            val article = doc("example.org/story", p(intro), h("A later section"), p("More reporting."))
            assertNull(article.opening.headline)
            assertEquals(article.blocks, article.bodyBlocks)
            val known = article.copy(title = "A later section")
            assertEquals(known.blocks, known.bodyBlocks)
        }
        val untitled = doc("Captured text", p("Only one paragraph."))
        assertNull(untitled.opening.headline)
        assertEquals(untitled.blocks, untitled.bodyBlocks)
    }

    @Test fun urlConfirmsUnmarkedHeadlineWithoutCrossingRealProse() {
        val title = "After the Storm, the Harbor Reopens"
        val first = p("The first ship returned at noon.")
        val url = "https://example.org/news/after-the-storm-the-harbor-reopens-ac123456?shared=1"
        val cached = doc("Captured text", p("Market Data"), p(title), first).copy(sourceLabel = url)
        assertEquals(title, cached.opening.headline)
        assertEquals(listOf(first), cached.bodyBlocks)
        val tab = cached.copy(title = "$title | Evening News", blocks = listOf(p("Evening News"), p(title), first))
        assertEquals(title, tab.opening.headline)
        assertEquals(listOf(first), tab.bodyBlocks)
        val withIntro = cached.copy(blocks = listOf(first, p(title)))
        assertEquals(withIntro.blocks, withIntro.bodyBlocks)
    }

    @Test fun usesActivePresentationWithoutRewritingSourceAndDoesNotApplyWebRulesToPdf() {
        val web = doc("Captured text", h("Old title"), p("Old paragraph.")).copy(
            presentation = ReaderPresentation("model", 1, blocks = listOf(h("Updated title"), p("Updated paragraph."))))
        assertEquals("Updated title", web.opening.headline)
        assertEquals(listOf(p("Updated paragraph.")), web.bodyBlocks)
        assertEquals("Old title", web.blocks.first().text)
        val pdf = doc("My paper.pdf", h("Abstract"), p("We introduce a method.")).copy(kind = DocumentKind.PDF)
        assertEquals("My paper.pdf", pdf.opening.headline)
        assertEquals(pdf.blocks, pdf.bodyBlocks)
    }

    @Test fun headlineOnlyIsShownOnceAndCanStillBeSpoken() {
        val article = doc("Captured text", h("A very short dispatch")).copy(sourceLabel = "capture://headline-only")
        assertEquals("A very short dispatch", article.opening.headline)
        assertTrue(article.bodyBlocks.isEmpty())
        ReaderPlaybackStore.loadDocument(article)
        assertEquals("A very short dispatch.", ReaderPlaybackStore.currentSegmentText())
        assertEquals(0, documentListIndexForBlock(article, ReaderPlaybackStore.currentBlockIndex()))
    }

    @Test fun backLabelUsesPanelHeadlineOrPreviousArticleButAlwaysKeepsNavigationTarget() {
        val fallback = "Previous article"
        val previous = doc("Captured text", h("The earlier story"), p("The article begins."))
        assertEquals(PreviousDocumentEntry(previous.sourceLabel, "The earlier story"), previous.asPreviousDocument(fallback))
        for (title in listOf("Captured text", "example.org/story", "")) {
            val unnamed = previous.copy(title = title, blocks = listOf(p("Just the article text.")))
            assertEquals(PreviousDocumentEntry(unnamed.sourceLabel, fallback), unnamed.asPreviousDocument(fallback))
        }
    }
}
