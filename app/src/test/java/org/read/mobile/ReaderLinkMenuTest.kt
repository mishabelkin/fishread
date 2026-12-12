package org.read.mobile

import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test

class ReaderLinkMenuTest {
    @Test fun previewShowsLinkedPhraseAndHostButOpensExactDestination() {
        val url = "https://www.example.org:8443/reports/one?ref=news#table"
        val text = "Read the first report today."
        val block = ReaderBlock(ReaderBlockType.Paragraph, text, listOf(ReaderLink(9, 21, url)))
        assertEquals(ReaderMenuLink("first report", "example.org:8443", url), readerMenuLinkAt(block, 15))
        assertNull(readerMenuLinkAt(block, 21))
        assertNull(readerMenuLinkAt(block.copy(links = listOf(ReaderLink(9, 99, url))), 15))
        assertNull(readerMenuLinkAt(block.copy(links = listOf(ReaderLink(9, 21, "javascript:alert(1)"))), 15))
    }

    @Test fun menuFlipsAndClampsNearWindowEdges() {
        val window = IntSize(400, 800)
        val menu = IntSize(260, 195)
        fun place(x: Int, y: Int) = LinkMenuPosition(IntOffset(x, y), 12, 24, 48)
            .calculatePosition(IntRect.Zero, window, LayoutDirection.Ltr, menu)
        assertEquals(IntOffset(70, 193), place(200, 400))
        assertEquals(IntOffset(12, 42), place(5, 30))
        assertEquals(IntOffset(128, 545), place(395, 794))
    }
}
