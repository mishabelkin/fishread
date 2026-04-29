package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleChromeClassifierTest {

    @Test
    fun classifyArticleChromeBlock_skipsInlineCommentControlsAfterBodyStarts() {
        val decision = classifyArticleChromeBlock(
            text = "View comments (8)",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, decision.type)
    }

    @Test
    fun classifyArticleChromeBlock_stopsCommentThreadOnlyAfterBodyStarts() {
        val beforeBody = classifyArticleChromeBlock(
            text = "Discussion about this post",
            blockType = ReaderBlockType.Heading,
            bodyStarted = false
        )
        val afterBody = classifyArticleChromeBlock(
            text = "Discussion about this post",
            blockType = ReaderBlockType.Heading,
            bodyStarted = true
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, beforeBody.type)
        assertEquals(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, afterBody.type)
    }

    @Test
    fun classifyArticleChromeBlock_stopsFooterClusterAfterBodyStarts() {
        val decision = classifyArticleChromeBlock(
            text = "Contact Us Site Map Subscriptions Privacy Policy Terms of Service",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true
        )

        assertEquals(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, decision.type)
    }

    @Test
    fun classifyArticleChromeBlock_skipsSubstackRecommendationWidget() {
        val decision = classifyArticleChromeBlock(
            text = "Nicholas Decker's avatar Misha Belkin's avatar Tabs Top Latest Substack Scott Alexander",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, decision.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsLinkedArticleProse() {
        val decision = classifyArticleChromeBlock(
            text = "Last year, the foundation terminated hundreds of active research awards in layoffs or forced retirements, officials said after the announcement.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true
        )

        assertTrue(decision.shouldKeep)
    }
}
