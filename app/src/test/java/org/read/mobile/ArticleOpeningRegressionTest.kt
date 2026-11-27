package org.read.mobile

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArticleOpeningRegressionTest {
    private val headline = "Why the Nikkei Rally Matters to Local Banks"
    private val lede = "The S&P 500 rose 2% on Tuesday, but regional banks saw little change in the cost of financing new loans."
    private val second = "Lenders interviewed for the report said they expected the difference to persist throughout the coming year."
    private val wsj = "https://www.wsj.com/markets/local-banks"

    // Opening blocks as stored by two independent Chrome fish-button captures.
    private val spokenRibbon = "Nasdaq Russell 2000 U.S. 10 Yr, 27/32, 4.863% rising Gold Bitcoin Crude Oil Dollar Index, 98.71, 0.04% rising KBW Nasdaq Bank Index, 163.73, 0.35% rising S&P GSCI Index Spot, 650.30, 0.76% rising"
    private val topicRail = "Nvidia Saga Jensen Huang Returns How It Happened Timeline DC Pushback Streetwise | AI Problems Alice Huang Corporate Culture Founder Mode"

    @Test fun capturedPhoneOpeningsYieldTheArticleTitleAndOrderedBody() {
        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val cases = listOf(
            Triple("nvidia-tells-partners-to-pause-shipments-to-southeast-asia-5b791cb0", "Nvidia Tells Partners to Pause Shipments to Southeast Asia", topicRail),
            Triple("a-game-changing-move-just-gave-america-the-edge-over-china-in-ai-53492e2c", "A Game-Changing Move Just Gave America the Edge Over China in AI", "$topicRail TECHNOLOGY")
        )
        for ((slug, title, rail) in cases) {
            val url = "https://wsj.com/tech/$slug?mod=mhp"
            val captured = trimBrowserFallbackBlocks(listOf(spokenRibbon, rail, title, lede, second), url)
            assertEquals(listOf(title, lede, second), captured)
            val doc = loader.loadFromPlainText(captured.joinToString("\n\n"), sourceLabel = url)
            assertEquals(title, doc.title)
            assertEquals(listOf(lede, second), doc.blocks.map { it.text })
        }
    }

    @Test fun pensionsCaptureUsesSameHeadlineAndDeckOnFreshOpenAndCacheReplay() {
        // The first three blocks as saved by the phone, including their boundaries.
        val menu = "Markets Coverage The latest news & analysis Across the Markets Economy Streetwise Stocks Quick Takes Market Data Your Money Newsletter Signup"
        val title = "Pensions Trusted by Millions of Industrial Workers Make a Surprising Comeback"
        val deck = "An ironworkers\u2019 retirement plan is now fully funded, thanks largely to the U.S. stock market\u2019s yearslong rally"
        val url = "https://wsj.com/finance/investing/pensions-trusted-by-millions-of-industrial-workers-make-a-surprising-comeback-9937ea46"
        val body = listOf(deck, lede, second)
        val raw = listOf(menu, title) + body
        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val fresh = loader.loadFromPlainText(trimBrowserFallbackBlocks(raw, url).joinToString("\n\n"), sourceLabel = url)
        val cached = fresh.copy(title = "Captured text", blocks = raw.mapIndexed { i, text ->
            ReaderBlock(if (i == 1) ReaderBlockType.Heading else ReaderBlockType.Paragraph, text)
        })
        for (doc in listOf(fresh, cached)) {
            assertEquals(title, doc.opening.headline)
            assertEquals(body, doc.bodyBlocks.map { it.text })
        }
        assertEquals(2, cached.opening.firstBodyIndex)
    }

    @Test fun labelRunsAreOnlyRemovedWithAnIndependentlyConfirmedHeadline() {
        val menu = "Arts & Culture News and analysis Film Music Theater Visual Arts Sign In"
        val title = "A New Hall Opens"
        val url = "https://example.org/culture/a-new-hall-opens"
        val body = listOf(title, second)
        assertEquals(body, trimTopicRailBeforeUrlHeadline(listOf(menu) + body, url))
        for (intro in listOf("In the gallery, the button is marked Sign In", "Before we begin", lede)) {
            val original = listOf(menu, intro) + body
            assertEquals(original, trimTopicRailBeforeUrlHeadline(original, url))
        }
        val original = listOf(menu) + body
        assertEquals(original, trimTopicRailBeforeUrlHeadline(original, "https://example.org/something-else"))
    }

    @Test fun embedCopyNoticeInMiddleOfGolfArticleIsSkippedInBrowserAndDom() {
        val url = "https://wsj.com/lifestyle/east-potomac-golf-course-trump-renovation-e8920d92"
        val title = "Anarchy Breaks Out at One of America\u2019s Most Beloved Public Golf Courses"
        val deck = "No tees, no bathrooms, no problem. Locals are playing through as Trump\u2019s plan to upgrade Washington, D.C.\u2019s East Potomac track stall."
        val after = "Estrella and his crew didn\u2019t need a reservation or even any money."
        val prose = "The help page says \u201cEmbed code copied to clipboard\u201d when the reader presses the button."
        for (notice in listOf("YOU MAY ALSO LIKE Embed code copied to clipboard", "Embed code copied", "Embed code copied to the clipboard.")) {
            val expected = listOf(deck, after, prose)
            val capture = listOf(title, deck, notice, after, prose)
            assertEquals(listOf(title) + expected, trimBrowserFallbackBlocks(capture, url))
            val html = "<article><h1>$title</h1><p>$deck</p><h2>$notice</h2><p>$after</p><p>$prose</p></article>"
            val doc = ReaderDocumentLoader(RuntimeEnvironment.getApplication()).loadFromHtml(html, url)
            assertEquals(expected, doc.bodyBlocks.map { it.text })
        }
    }

    @Test fun embedNoticeIsSkippedAcrossPublishersAndWithoutABrowserUrl() {
        val title = "Inside the Archive"
        val first = "The town archive opened on Monday with interviews from more than forty local families."
        val last = "The instructions say that the words 'Embed code copied' will appear after you press the button."
        val notice = "YOU MAY ALSO LIKE: Embed code copied to the clipboard!"
        val raw = listOf(title, first, notice, last)
        val html = "<article><h1>$title</h1><p>$first</p><p>$notice</p><p>$last</p></article>"
        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        for (source in listOf("https://www.nytimes.com/test/archive", "https://sample.substack.com/p/archive",
                "https://example.org/articles/archive", null)) {
            assertEquals("capture: $source", listOf(title, first, last), trimBrowserFallbackBlocks(raw, source))
            if (source != null) {
                val doc = loader.loadFromHtml(html, source)
                assertEquals("HTML: $source", listOf(first, last), doc.bodyBlocks.map { it.text })
            }
        }
    }

    @Test fun spokenRibbonWithoutUrlKeepsTheFollowingProseEvenWithNoHeadline() {
        val parts = listOf("Nasdaq Russell 2000", "U.S. 10 Yr, 27/32, 4.863% falling",
            "Gold Bitcoin Crude Oil Dollar Index, 98.71, 0.04% rising")
        assertEquals(listOf(lede, second), trimBrowserFallbackBlocks(parts + listOf(lede, second)))
    }

    @Test fun neverUseTheUrlHeadlineToSkipAnArticleParagraph() {
        val url = "https://example.org/why-the-nikkei-rally-matters-to-local-banks"
        assertEquals(listOf(lede, headline, second),
            trimBrowserFallbackBlocks(listOf(spokenRibbon, lede, headline, second), url))
    }

    @Test fun wsjAuthorLinkIsNotAHeadingAndDoesNotEatTheNextSentence() {
        val author = "By Anissa Gardizy"
        val profile = ", page for Anissa Gardizy Updated"
        val article = listOf(headline, author, lede, second)
        assertEquals(article, trimBrowserFallbackBlocks(listOf(headline, author, profile, lede, second), wsj))
        assertEquals(article, trimBrowserFallbackBlocks(listOf(headline, author, "$profile $lede", second), wsj))
        assertEquals("", stripInlineArticleChromeFragments(", page for Anissa Gardizy", wsj))
        assertEquals("", stripInlineArticleChromeFragments(", page for Anissa Gardizy Updated", null))
        val properNounLede = "The White House released the report."
        assertEquals(properNounLede, stripInlineArticleChromeFragments(
            "Author page for Jon Emont Jon Emont $properNounLede", wsj))
        assertEquals(lede, stripInlineArticleChromeFragments("Author page for Anissa Gardizy Updated $lede", wsj))
        assertEquals("Updated Nov. 26, 2026", stripInlineArticleChromeFragments("$profile Nov. 26, 2026", wsj))
        val prose = "The team created a page for Anissa Gardizy to review."
        assertEquals(prose, stripInlineArticleChromeFragments(prose, wsj))
    }

    @Test fun htmlDoesNotImportAnAuthorProfileAsMetadataOrArticleText() {
        val html = """
            <article><h1>$headline</h1><span class="byline">By Anissa Gardizy</span>
            <div class="author-link">, page for Anissa Gardizy Updated</div>
            <p>$lede</p><section data-testid="author-bio">
            <h2>About the author</h2><p>The writer grew up near the harbor and now lives overseas.</p>
            </section><p>$second</p></article>
        """.trimIndent()
        val doc = ReaderDocumentLoader(RuntimeEnvironment.getApplication()).loadFromHtml(html, wsj)
        assertEquals(listOf("By Anissa Gardizy"), doc.metadataBlocks.map { it.text })
        assertEquals(listOf(lede, second), doc.blocks.map { it.text })
    }

    @Test fun phoneCaptionAndCreditDoNotSwallowTheFollowingParagraph() {
        val captionPrefixes = listOf(
            "Nvidia Chief Executive Jensen Huang.ANN WANG/REUTERS ",
            "page for Jon Emont Updated U.S. officials have begun vetting Nvidia chip owners. CARLOS BARRIA/REUTERS ",
            "A view of the harbor after the storm. Jane Doe/Getty Images "
        )
        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        for (prefix in captionPrefixes) {
            val article = listOf(headline, lede, second)
            assertEquals(article, trimBrowserFallbackBlocks(listOf(headline, prefix + lede, second), wsj))
            val html = "<article><h1>$headline</h1><p>$prefix$lede</p><p>$second</p></article>"
            assertEquals(listOf(lede, second), loader.loadFromHtml(html, wsj).blocks.map { it.text })
        }
    }

    @Test fun captionCleanupPreservesBodyOnBothSidesOfAPhoto() {
        val fused = "$lede A photo of the harbor. JANE DOE/AP $second"
        assertEquals("$lede $second", stripInlineArticleChromeFragments(fused, wsj))
        val ambiguous = "Officials said they will return tomorrow."
        assertEquals("$ambiguous $second", stripInlineArticleChromeFragments("$ambiguous JANE DOE/AP $second", wsj))
        val attribution = "The paper cited a Reuters/AP investigation about the decline in lending."
        assertEquals(attribution, stripInlineArticleChromeFragments(attribution, wsj))
    }

    @Test @Config(sdk = [28])
    fun chromeCaptionContainerIsExcludedWithoutGuessingFromItsChildText() {
        fun node(label: String, y: Int) = AccessibilityNodeInfo.obtain().apply {
            text = label
            className = "android.widget.TextView"
            packageName = "com.android.chrome"
            isVisibleToUser = true
            setBoundsInScreen(Rect(20, y, 950, y + 80))
        }
        val root = node("", 0)
        val caption = node("", 400).apply { viewIdResourceName = "com.android.chrome:id/photo_caption_12" }
        val profile = node("", 500).apply { viewIdResourceName = "com.android.chrome:id/author_profile_card" }
        shadowOf(profile).addChild(node("The writer lives overseas and has four cats.", 500))
        shadowOf(caption).addChild(node("The boats in the harbor before the storm.", 400))
        shadowOf(root).addChild(node(lede, 100))
        shadowOf(root).addChild(caption)
        shadowOf(root).addChild(profile)
        shadowOf(root).addChild(node(second, 700))
        assertEquals(listOf(lede, second),
            ReadAccessibilityService().extractCapturedBlocks(root, visibleOnly = false, preserveSourceOrder = true))
    }

    @Test fun captureStartsAtHeadlineAfterFragmentedMarketRibbon() {
        val article = listOf(headline, lede, second)
        val header = listOf("Skip to Main Content", "Market Data", "DJIA", "42,010.12", "+0.63%",
            "S&P 500", "5,810.24", "-0.42%", "Nasdaq", "18,450.11", "+0.75%",
            "World Business Politics Economy Markets Opinion")
        assertEquals(article, trimBrowserFallbackBlocks(header + article, wsj))
    }

    @Test fun captureRetainsHeadlineFusedToMarketQuotesWithoutPublisherHint() {
        val ribbon = "DJIA 42,010.12 +0.63%   S&P 500 5,810.24 -0.42%"
        assertEquals(listOf(headline, lede, second),
            trimBrowserFallbackBlocks(listOf("$ribbon $headline", lede, second)))
    }

    @Test fun captureWithoutAHeadlineKeepsTheFirstParagraph() {
        assertEquals(listOf(lede, second), trimBrowserFallbackBlocks(
            listOf("S&P 500 5,810.24 -0.42%", lede, second), "https://example.org/finance"))
    }

    @Test fun tabTitleConfirmsHeadlineBeyondFirstScreenOfMenus() {
        val article = listOf(headline, lede, second)
        val header = listOf("$headline | Daily Edition", "The Financial Daily", "Market Data", "DJIA",
            "S&P 500", "Nasdaq", "FTSE 100", "Gold", "Latest", "Today's Edition")
        assertEquals(article, trimBrowserFallbackBlocks(header + article))
    }

    @Test fun neverSkipOpeningProseToReachALaterHeading() {
        val blocks = listOf("$headline | Daily Edition", "Market Data", lede, headline, second)
        assertEquals(blocks, trimToRepeatedPublicationHeadline(blocks))
    }

    @Test fun splitSectionLinksDoNotPrecedeTheHeadlineOfAGeneralNewsArticle() {
        val title = "After the Storm, Islanders Rebuild Their Harbor"
        val first = "The island's fishing fleet returned on Monday to a harbor the residents had spent months rebuilding."
        val article = listOf(title, first)
        val header = listOf("$title - Evening News", "Evening News", "World", "Business", "Politics",
            "Opinion", "Culture", "Sports", "Today's Edition")
        assertEquals(article, trimBrowserFallbackBlocks(header + article, "https://example.org/local"))
    }

    @Test @Config(sdk = [28])
    fun fishCaptureUsesChromeHeadingEvenWhenQuoteValuesAreNotExposed() {
        val article = listOf(headline, lede, second)
        val root = AccessibilityNodeInfo.obtain()
        val labels = listOf("The Financial Daily", "Nasdaq", "Hang Seng", "Nikkei") + article
        labels.forEachIndexed { i, label ->
            val node = AccessibilityNodeInfo.obtain().apply {
                text = label
                packageName = "com.android.chrome"
                className = "android.widget.TextView"
                isVisibleToUser = true
                isHeading = label == headline
                setBoundsInScreen(Rect(20, 100 + i * 200, 950, 180 + i * 200))
            }
            shadowOf(root).addChild(node)
        }
        val captured = ReadAccessibilityService().extractCapturedBlocks(root, visibleOnly = false, preserveSourceOrder = true)
        assertEquals(article, trimBrowserFallbackBlocks(captured, wsj))
    }

    @Test fun marketLanguageIsNotEvidenceThatAHeadlineIsChrome() {
        for (title in listOf(headline, "Nikkei and Kospi Investors Watch the Same Numbers", "S&P 500 Gains 2% as Banks Rally",
            "Gold +3% Is What Investors Expect")) {
            val article = listOf(title, lede, second)
            assertEquals(article, trimBrowserFallbackBlocks(article, wsj))
        }
    }

    @Test fun htmlUsesArticleHeadlineInsteadOfMastheadAndQuoteBoard() {
        val html = """
            <html><head><title>Daily Edition</title><meta property="og:title" content="Daily Edition"></head><body>
            <nav><time>Market prices as of 10:30 Eastern</time></nav><article>
            <div class="market-ticker"><p>DJIA 42,010.12 +0.63% S&amp;P 500 5,810.24 -0.42%</p></div>
            <p>World Business Politics Economy Markets Opinion Technology Sports</p>
            <header><h1>$headline</h1></header>
            <p>$lede</p><p>$second</p></article></body></html>
        """.trimIndent()
        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        for (source in listOf(wsj, "https://example.org/finance")) {
            val doc = loader.loadFromHtml(html, source)
            assertEquals(headline, doc.title)
            assertEquals(listOf(lede, second), doc.blocks.map { it.text })
        }
    }
}
