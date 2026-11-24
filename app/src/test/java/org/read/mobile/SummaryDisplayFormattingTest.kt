package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class SummaryDisplayFormattingTest {

    @Test
    fun buildSummaryDisplayLinesForUi_keepsBulletContinuationLinesTogether() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Overview:
            A short overview.

            Key points:
            - First point starts here
            and continues on the next line.
            - Second point is separate.
            """.trimIndent()
        )

        val bulletLines = lines.filter { it.kind == SummaryDisplayLineKind.Bullet }

        assertEquals(2, bulletLines.size)
        assertEquals(
            "First point starts here and continues on the next line.",
            bulletLines[0].text
        )
        assertEquals("Second point is separate.", bulletLines[1].text)
    }

    @Test
    fun buildSummaryDisplayLinesForUi_splitsInlineBulletsIntoSeparateItems() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Overview:
            A short overview.

            Key points:
            - First point. - Second point. - Third point.
            """.trimIndent()
        )

        val bulletLines = lines.filter { it.kind == SummaryDisplayLineKind.Bullet }

        assertEquals(3, bulletLines.size)
        assertEquals("First point.", bulletLines[0].text)
        assertEquals("Second point.", bulletLines[1].text)
        assertEquals("Third point.", bulletLines[2].text)
    }

    @Test
    fun buildSummaryDisplayLinesForUi_startsNewBulletsForStandaloneLinesInBulletSection() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Overview:
            A short overview.

            Key points:
            - First point.
            Second point.
            Third point.
            """.trimIndent()
        )

        val bulletLines = lines.filter { it.kind == SummaryDisplayLineKind.Bullet }

        assertEquals(3, bulletLines.size)
        assertEquals("First point.", bulletLines[0].text)
        assertEquals("Second point.", bulletLines[1].text)
        assertEquals("Third point.", bulletLines[2].text)
    }

    @Test
    fun buildSummaryDisplayLinesForUi_keepsYearsAndVersionsInsideSentences() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Overview:
            The company was founded in 2015. It grew quickly and went public in 2021. Revenue then doubled with version 2.0.1 of the product.
            """.trimIndent()
        )

        val text = lines.joinToString(" ") { it.text }
        assertEquals(0, lines.count { it.kind == SummaryDisplayLineKind.Bullet })
        org.junit.Assert.assertTrue(text, text.contains("founded in 2015. It grew quickly and went public in 2021."))
        org.junit.Assert.assertTrue(text, text.contains("version 2.0.1"))
    }

    @Test
    fun summarySpeechText_readsHeadingsAsCuesAndBulletsAsSentences() {
        val spoken = summarySpeechText(
            """
            Overview:
            The agency changed its rules

            Key points:
            - Prices rose in 2024
            - Costs fell.
            """.trimIndent()
        )

        assertEquals(
            "Overview.\nThe agency changed its rules.\nKey points.\nPrices rose in 2024.\nCosts fell.",
            spoken
        )
    }

    @Test
    fun buildSummaryDisplayLinesForUi_splitsNumberedKeyPoints() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Key points:
            1. Sales rose in 2024. 2. Costs fell sharply. 3. Margins improved.
            """.trimIndent()
        )

        val bulletLines = lines.filter { it.kind == SummaryDisplayLineKind.Bullet }
        assertEquals(listOf("Sales rose in 2024.", "Costs fell sharply.", "Margins improved."), bulletLines.map { it.text })
    }

    @Test
    fun buildSummaryDisplayLinesForUi_handlesOnDeviceGluedBulletMarkers() {
        val lines = buildSummaryDisplayLinesForUi(
            """
            Overview:The document argues that AI reasoning models exhibit emergent, multi-agent-like behavior within themselves, termed "societies of thought."
            Key points:- Frontier reasoning models spontaneously generate internal debates and conversations, exhibiting multi-perspective interactions within their own chain of thought.- This conversational structure accounts for the models' accuracy advantage on hard reasoning tasks, suggesting that robust reasoning is a social process.-AI governance requires building in conflict and oversight mechanisms, mirroring human institutions, to ensure accountability and prevent unintended consequences.
            """.trimIndent()
        )

        val bulletLines = lines.filter { it.kind == SummaryDisplayLineKind.Bullet }

        assertEquals(3, bulletLines.size)
        assertEquals(
            "Frontier reasoning models spontaneously generate internal debates and conversations, exhibiting multi-perspective interactions within their own chain of thought.",
            bulletLines[0].text
        )
        assertEquals(
            "This conversational structure accounts for the models' accuracy advantage on hard reasoning tasks, suggesting that robust reasoning is a social process.",
            bulletLines[1].text
        )
        assertEquals(
            "AI governance requires building in conflict and oversight mechanisms, mirroring human institutions, to ensure accountability and prevent unintended consequences.",
            bulletLines[2].text
        )
    }
}
