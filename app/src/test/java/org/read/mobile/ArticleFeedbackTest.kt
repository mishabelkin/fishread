package org.read.mobile

import org.junit.Assert.*
import org.junit.Test

class ArticleFeedbackTest {
    private val first = "A complete short article is not necessarily a truncated one."
    private val long = "The council met on Tuesday to consider a new route along the river. " +
        "Engineers reviewed the existing bridges and the costs of operating a seasonal ferry."
    private fun article(vararg paragraphs: String) = ReaderDocument(
        "Field notes", "https://example.org/notes", DocumentKind.WEB, 1, paragraphs.size, 0,
        emptyList(), emptyList(), paragraphs.map { ReaderBlock(ReaderBlockType.Paragraph, it) }
    )

    @Test fun warningsNeedEvidenceNotJustAShortOrLinkedArticle() {
        assertTrue(extractionWarnings(article(first)).isEmpty())
        assertTrue(extractionWarnings(article(long, "Share", first)).isEmpty())
        assertTrue(extractionWarnings(article(long, long).copy(kind = DocumentKind.PDF)).isEmpty())
        val linked = article(long).copy(blocks = listOf(ReaderBlock(ReaderBlockType.Paragraph, long,
            listOf(ReaderLink(0, long.length, "https://example.org/report")))))
        assertTrue(extractionWarnings(linked).isEmpty())
    }

    @Test fun flagsCutoffsAndAccessPromptsWithoutInventingAPercentage() {
        assertEquals(setOf(ExtractionWarning.Incomplete), extractionWarnings(article()))
        assertEquals(setOf(ExtractionWarning.Incomplete), extractionWarnings(article("The next step is to")))
        assertEquals(setOf(ExtractionWarning.LimitedAccess),
            extractionWarnings(article(first, "Subscribe to continue reading.")))
    }

    @Test fun repetitionAndControlsAreIndependentAndReevaluatedAfterHiding() {
        val doc = article(long, "Share", "Subscribe", long.uppercase().replace(" ", "  "), first)
        assertEquals(setOf(ExtractionWarning.Repeated, ExtractionWarning.PageControls), extractionWarnings(doc))
        val hidden = doc.withReports(mapOf(1 to JunkReason.Navigation, 3 to JunkReason.Other))
        assertTrue(extractionWarnings(hidden).isEmpty())
        assertEquals(doc.blocks, hidden.blocks)
    }

    @Test fun onlyTheSelectedOccurrenceIsHiddenAndAmbiguityOnRefreshFailsOpen() {
        val doc = article(first, long, first)
        val hidden = doc.withReports(mapOf(2 to JunkReason.Other))
        assertEquals(first, hidden.displayBlocks.first().text)
        assertEquals("", hidden.displayBlocks.last().text)
        assertEquals(hidden, doc.reconcileWith(hidden))
        assertTrue(article("Added.", first, long, first).reconcileWith(hidden).junkReports.isEmpty())
        assertTrue(doc.copy(sourceLabel = "https://example.org/elsewhere").reconcileWith(hidden).junkReports.isEmpty())
    }
}
