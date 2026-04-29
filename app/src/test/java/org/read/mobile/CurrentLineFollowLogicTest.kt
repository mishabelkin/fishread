package org.read.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentLineFollowLogicTest {

    @Test
    fun shouldPauseAutoFollowForDrag_onlyWhenReaderIsVisibleAndSpeaking() {
        assertTrue(
            shouldPauseAutoFollowForDrag(
                showDocument = true,
                manualReaderDragActive = true,
                visualPlaybackIsSpeaking = true
            )
        )
        assertFalse(
            shouldPauseAutoFollowForDrag(
                showDocument = true,
                manualReaderDragActive = false,
                visualPlaybackIsSpeaking = true
            )
        )
        assertFalse(
            shouldPauseAutoFollowForDrag(
                showDocument = false,
                manualReaderDragActive = true,
                visualPlaybackIsSpeaking = true
            )
        )
    }

    @Test
    fun documentListPrefixCount_alwaysAccountsForDocumentInfoCard() {
        val documentWithoutMetadata = ReaderDocument(
            title = "Article",
            sourceLabel = "https://example.com/article",
            kind = DocumentKind.WEB,
            pageCount = 1,
            paragraphCount = 1,
            headingCount = 0,
            metadataBlocks = emptyList(),
            footnoteBlocks = emptyList(),
            blocks = listOf(ReaderBlock(ReaderBlockType.Paragraph, "Readable body."))
        )
        val documentWithMetadata = documentWithoutMetadata.copy(
            metadataBlocks = listOf(ReaderBlock(ReaderBlockType.Metadata, "Author"))
        )

        assertEquals(1, documentListPrefixCount(documentWithoutMetadata))
        assertEquals(1, documentListPrefixCount(documentWithMetadata))
    }

    @Test
    fun calculateCurrentLineFollowScrollDelta_doesNotMoveLineInsideReadingBand() {
        assertNull(
            calculateCurrentLineFollowScrollDelta(
                viewportStartPx = 0f,
                viewportEndPx = 1000f,
                currentLineTopPx = 360f,
                currentLineBottomPx = 400f,
                bottomReservePx = 96f
            )
        )
    }

    @Test
    fun calculateCurrentLineFollowScrollDelta_movesLowLineTowardUpperMiddle() {
        val delta = calculateCurrentLineFollowScrollDelta(
            viewportStartPx = 0f,
            viewportEndPx = 1000f,
            currentLineTopPx = 660f,
            currentLineBottomPx = 700f,
            bottomReservePx = 96f
        )

        assertEquals(352.64f, delta ?: 0f, 0.01f)
    }

    @Test
    fun calculateCurrentLineFollowScrollDelta_usesBottomReserveForControls() {
        val withoutReserve = calculateCurrentLineFollowScrollDelta(
            viewportStartPx = 0f,
            viewportEndPx = 1000f,
            currentLineTopPx = 550f,
            currentLineBottomPx = 570f,
            bottomReservePx = 0f
        )
        val withReserve = calculateCurrentLineFollowScrollDelta(
            viewportStartPx = 0f,
            viewportEndPx = 1000f,
            currentLineTopPx = 550f,
            currentLineBottomPx = 570f,
            bottomReservePx = 96f
        )

        assertNull(withoutReserve)
        assertEquals(242.64f, withReserve ?: 0f, 0.01f)
    }

    @Test
    fun calculateCurrentLineFollowScrollDelta_movesHighLineDownTowardReadingBand() {
        val delta = calculateCurrentLineFollowScrollDelta(
            viewportStartPx = 0f,
            viewportEndPx = 1000f,
            currentLineTopPx = 80f,
            currentLineBottomPx = 120f,
            bottomReservePx = 96f
        )

        assertEquals(-227.36f, delta ?: 0f, 0.01f)
    }
}
