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

    @Test
    fun classifyArticleChromeBlock_skipsWsjUtilityAndMarketChromeOnWsjSources() {
        val decision = classifyArticleChromeBlock(
            text = "ARTIFICIAL INTELLIGENCE Skip to... falling Nikkei, Author page for Amrith Ramkumar Amrith Ramkumar Hang Seng, Shanghai, BSE Sensex, rising Singapore, Kospi,",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, decision.type)
    }

    @Test
    fun classifyArticleChromeBlock_skipsCaptionsWithAgencyCreditSuffix() {
        val decision = classifyArticleChromeBlock(
            text = "Anthropic Chief Executive Dario Amodei DENIS BALIBOUSE/REUTERS",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, decision.type)
    }

    @Test
    fun classifyArticleChromeBlock_stopsWsjFooterAndNewsletterTailAfterBody() {
        val furtherReading = classifyArticleChromeBlock(
            text = "The Global AI Race Coverage of advancements in artificial intelligence, selected by the editors GET WSJ'S AI NEWSLETTER",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )
        val footer = classifyArticleChromeBlock(
            text = "Market Data Powered by Celtra Copyright 2026 Dow Jones & Company, Inc. All Rights Reserved.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, furtherReading.type)
        assertEquals(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, footer.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsProseMentioningAdTechVendorTokens() {
        val doubleclickProse = classifyArticleChromeBlock(
            text = "Google acquired DoubleClick in 2008 and folded it into its advertising stack.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )
        val cookiePolicyProse = classifyArticleChromeBlock(
            text = "Regulators asked the company to rewrite its cookie policy in plain language.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.KEEP_ARTICLE, doubleclickProse.type)
        assertEquals(ArticleChromeDecisionType.KEEP_ARTICLE, cookiePolicyProse.type)
    }

    @Test
    fun classifyArticleChromeBlock_stillDropsAdFrameLabelRuns() {
        // The exact reason (inline label vs unsafe junk) is precedence detail;
        // the invariant is that a vendor label run never survives as article.
        val decision = classifyArticleChromeBlock(
            text = "Powered by Celtra",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.type != ArticleChromeDecisionType.KEEP_ARTICLE)
    }

    @Test
    fun stripInlineArticleChromeFragments_removesWsjInlineWidgetsOnWsjSources() {
        val stripped = stripInlineArticleChromeFragments(
            "The discussions between Anthropic and the White House are meant to address the risks and have served as an Utility Bar attempt to repair the relationship.",
            sourceLabel = WSJ_SOURCE
        )

        assertEquals(
            "The discussions between Anthropic and the White House are meant to address the risks and have served as an attempt to repair the relationship.",
            stripped
        )
    }

    @Test
    fun stripInlineArticleChromeFragments_leavesProseAloneOffWsj() {
        val text = "The report offers a quick summary of the utility bar experiments and their read more implications."

        assertEquals(text, stripInlineArticleChromeFragments(text, sourceLabel = "https://example.com/post"))
    }

    @Test
    fun stripInlineArticleChromeFragments_keepsLinkedPassageAfterRemovingMailto() {
        val stripped = stripInlineArticleChromeFragments(
            "Write to the reporter at mailto:jane.doe@example.com with tips about the merger.",
            sourceLabel = "https://example.com/post"
        )

        assertEquals("Write to the reporter at with tips about the merger.", stripped)
    }

    @Test
    fun classifyArticleChromeBlock_keepsProseMentioningWireServices() {
        val decision = classifyArticleChromeBlock(
            text = "Reuters reported the deal closed on Friday, and Bloomberg News confirmed the price.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsClosingLineWithEmailAndComment() {
        val decision = classifyArticleChromeBlock(
            text = "He did not respond to an email seeking comment.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsProseMentioningAsianCities() {
        val nonWsj = classifyArticleChromeBlock(
            text = "Markets in Shanghai and Singapore rallied on Tuesday.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )
        val onWsj = classifyArticleChromeBlock(
            text = "Markets in Shanghai and Singapore rallied on Tuesday.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )

        assertTrue(nonWsj.shouldKeep)
        assertTrue(onWsj.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsParagraphDiscussingCopyright() {
        val decision = classifyArticleChromeBlock(
            text = "The copyright ruling means streaming services must license the recordings before making them available.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsProseStartingWithListen() {
        val prose = classifyArticleChromeBlock(
            text = "Listen to how the chief executive framed the decision during the earnings call.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )
        val durationChip = classifyArticleChromeBlock(
            text = "Listen · 3:12 min",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(prose.shouldKeep)
        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, durationChip.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsSentencesMentioningSocialPlatforms() {
        val decision = classifyArticleChromeBlock(
            text = "Meta owns Facebook and WhatsApp.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_dropsFooterLinkRowsButKeepsTopicalUtilityHeadings() {
        val footerRow = classifyArticleChromeBlock(
            text = "About Help Center Customer Support Accessibility",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )
        val topicalHeading = classifyArticleChromeBlock(
            text = "Privacy Policy Terms Explained",
            blockType = ReaderBlockType.Heading,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, footerRow.type)
        assertTrue(topicalHeading.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsSingleWordPlatformHeadings() {
        val threadsHeading = classifyArticleChromeBlock(
            text = "Threads",
            blockType = ReaderBlockType.Heading,
            bodyStarted = true,
            source = ArticleChromeSource.DOM
        )
        val actionRowHeading = classifyArticleChromeBlock(
            text = "Share Follow",
            blockType = ReaderBlockType.Heading,
            bodyStarted = true,
            source = ArticleChromeSource.DOM
        )

        assertTrue(threadsHeading.shouldKeep)
        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, actionRowHeading.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsUnpunctuatedProseWithScatteredActionWords() {
        val decision = classifyArticleChromeBlock(
            text = "Follow the money and share what you find with the newsroom",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.DOM
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsPlatformDeksButDropsShareRows() {
        val dek = classifyArticleChromeBlock(
            text = "Meta brings Threads to Facebook and Instagram",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.DOM
        )
        val shareRow = classifyArticleChromeBlock(
            text = "Facebook Twitter LinkedIn WhatsApp",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.DOM
        )

        assertTrue(dek.shouldKeep)
        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, shareRow.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsWsjMarketsProseButDropsTickerRows() {
        val marketsProse = classifyArticleChromeBlock(
            text = "The Nikkei and Kospi both fell more than two percent on Friday.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )
        val tickerRow = classifyArticleChromeBlock(
            text = "Nikkei 225 39910.55 0.82% Hang Seng 17718.61 1.05% Kospi 2891.35",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )

        assertTrue(marketsProse.shouldKeep)
        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, tickerRow.type)
    }

    @Test
    fun classifyArticleChromeBlock_keepsWsjSentencesMentioningWidgetWords() {
        val decision = classifyArticleChromeBlock(
            text = "The quick summary is that you should read more about the settlement.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = WSJ_SOURCE
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsSubscriptionsProseAfterBody() {
        val decision = classifyArticleChromeBlock(
            text = "Subscriptions to streaming services fell eight percent in the second quarter.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_keepsParagraphContainingMailtoLink() {
        val decision = classifyArticleChromeBlock(
            text = "Tips can be sent to the investigations team at mailto:tips@example.com or through the secure portal.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertTrue(decision.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_skipsNytTitleCaseCaptionCredits() {
        val caption = classifyArticleChromeBlock(
            text = "President Biden at the White House on Tuesday. Doug Mills/The New York Times",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )
        val prose = classifyArticleChromeBlock(
            text = "The investigation was led by ProPublica/The New York Times.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, caption.type)
        assertTrue(prose.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_skipsNytInterfaceLabelsOnNytOnly() {
        val onNyt = classifyArticleChromeBlock(
            text = "Share full article",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )
        val supportedBy = classifyArticleChromeBlock(
            text = "Supported by",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, onNyt.type)
        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, supportedBy.type)
    }

    @Test
    fun classifyArticleChromeBlock_stopsNytPrintFooterButKeepsCoverageProse() {
        val printFooter = classifyArticleChromeBlock(
            text = "A version of this article appears in print on Section A, Page 1 of the New York edition with the headline: The Reckoning.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )
        val coverageProse = classifyArticleChromeBlock(
            text = "Our coverage of the election showed a divided electorate.",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = NYT_SOURCE
        )

        assertEquals(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, printFooter.type)
        assertTrue(coverageProse.shouldKeep)
    }

    @Test
    fun classifyArticleChromeBlock_skipsBracketedListenChips() {
        val chip = classifyArticleChromeBlock(
            text = "Listen (2 min)",
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = true,
            source = ArticleChromeSource.ACCESSIBILITY
        )

        assertEquals(ArticleChromeDecisionType.SKIP_INLINE_CHROME, chip.type)
    }

    @Test
    fun hasSubstantialArticleBodyAhead_acceptsOneLongClosingParagraph() {
        val blocks = listOf(
            ReaderBlock(
                ReaderBlockType.Paragraph,
                "The final paragraph carries the conclusion of the investigation and explains why officials ultimately decided against filing further charges after the independent review was completed."
            )
        )

        assertTrue(hasSubstantialArticleBodyAhead(blocks, 0) { it })
    }

    @Test
    fun hasSubstantialArticleBodyAhead_rejectsRelatedHeadlineAndDeck() {
        val blocks = listOf(
            ReaderBlock(ReaderBlockType.Heading, "Inside the Battle Over AI Talent"),
            ReaderBlock(
                ReaderBlockType.Paragraph,
                "The competition for researchers has intensified across the technology industry as companies spend billions of dollars to secure experienced teams."
            )
        )

        assertTrue(!hasSubstantialArticleBodyAhead(blocks, 0) { it })
    }

    @Test
    fun hasSubstantialArticleBodyAhead_neverCrossesCopyrightFooter() {
        val blocks = listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "Copyright 2026 Example Media. All rights reserved."),
            ReaderBlock(
                ReaderBlockType.Paragraph,
                "This long recirculated paragraph appears after the footer and must never be interpreted as a continuation of the article body under any circumstances."
            )
        )

        assertTrue(!hasSubstantialArticleBodyAhead(blocks, 0) { it })
    }

    companion object {
        private const val WSJ_SOURCE =
            "https://www.wsj.com/tech/ai/white-house-opposes-anthropics-plan-dc281ab5"
        private const val NYT_SOURCE =
            "https://www.nytimes.com/2026/07/05/us/politics/example.html"
    }
}
