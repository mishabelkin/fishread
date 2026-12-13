package org.read.mobile

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderLinkedContentRegressionTest {
    private val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())

    @Test
    fun linkedIntroductionsAndQuotedAttributionsSurviveInReadingOrder() {
        val first = "The observers compared two estimates using independent measurements taken at several different locations."
        val last = "The final measurements agreed with the initial report and the observers published the data for others to examine."
        for (wrapper in listOf("class='story-body'", "class='body markup'")) {
            val text = extract("""
                <article><div $wrapper><p>$first</p>
                <p><a href='/example'>A counterexample</a><span>:</span></p>
                <blockquote><p><a href='/researcher'>River Chen</a><span>: Preliminary observations</span></p></blockquote>
                <p>Here are <a href='/tables'>some</a> <a href='/charts'>of the</a> <a href='/maps'>maps</a>.</p>
                <aside><a href='/newsletter'>Subscribe now</a></aside>
                <p>$last</p></div></article>
            """.trimIndent())
            assertEquals(listOf(first, "A counterexample:", "River Chen: Preliminary observations",
                "Here are some of the maps.", last).joinToString(" "), text.lines().joinToString(" "))
        }
    }

    @Test
    @Config(sdk = [28])
    fun fishPreservesLowercaseLinkedClausesBeforePunctuation() {
        val root = accessibilityNode("")
        val phrase = "about half of the survey participants said"
        val rest = ", when asked to choose, that they preferred to keep the existing timetable for the next three years."
        for ((text, clickable) in listOf("Only" to false, phrase to true, rest to false, "Share" to true)) {
            shadowOf(root).addChild(accessibilityNode(text, clickable))
        }
        val captured = ReadAccessibilityService().extractCapturedBlocks(root, visibleOnly = false, preserveSourceOrder = true)
        assertEquals(listOf("Only $phrase$rest"), trimBrowserFallbackBlocks(captured))
    }

    @Test
    fun ordinaryArticleKeepsShortAnswersAndProseAroundSocialControls() {
        assertArticleKeepsShortAnswersAndProse("<article>", "</article>")
    }

    @Test
    fun substackKeepsShortAnswersAndProseAroundSocialControls() {
        assertArticleKeepsShortAnswersAndProse(
            "<article data-testid='post-content'><div class='body markup'>", "</div></article>"
        )
    }

    private fun assertArticleKeepsShortAnswersAndProse(open: String, close: String) {
        val expected = listOf(
            "The team collected measurements throughout the winter to see whether warmer evenings changed the count of birds on the lake.",
            "Would the team find the same pattern after the lake froze over?",
            "No.",
            "Follow us through the measurements and the shift in the migration pattern becomes easier to explain.",
            "Most birds moved into deeper water before the shoreline froze, which allowed the observers to count them without disturbing the flock.",
            "At the end of the study the observers published their measurements and described the remaining uncertainty in a separate appendix."
        )
        val html = """
            <html><head><title>A field study</title></head><body>$open<h1>A field study</h1>
            <p>${expected[0]}</p><p>${expected[1]}</p><p><a href='/result'>${expected[2]}</a></p>
            <p><a href='/social'>Follow us on Instagram.</a></p><p>${expected[3]}</p>
            <p>Share this article.</p><p><a href='/share'>Share!</a></p>
            <div role='navigation'><button>Share</button></div><p>${expected[4]}</p><p>${expected[5]}</p>
            $close</body></html>
        """.trimIndent()
        val document = loader.loadFromHtml(html, "https://example.org/p/field-study")
        assertEquals(expected, document.blocks.filter { it.type == ReaderBlockType.Paragraph }.map { it.text })
    }

    @Test
    @Config(sdk = [28])
    fun fishCaptureKeepsLinkedAnswerAndRejectsSocialControls() {
        val expected = listOf(
            "The observers spent the winter tracking the birds and comparing their notes to see whether the first snowfall changed where the flock rested.",
            "Did the birds stay?",
            "No.",
            "Follow us on the return trip.",
            "Share this map with another observer and the difference becomes obvious.",
            "The two field teams published the independent counts along with their instrument readings so the observations could be checked in spring."
        )
        val root = accessibilityNode("")
        val labels = expected.take(3) + listOf("Follow us on Instagram.", "Share this article.") + expected.drop(3)
        labels.forEachIndexed { i, label ->
            val child = accessibilityNode(label, clickable = i in 2..4)
            child.setBoundsInScreen(Rect(20, 100 + i * 200, 950, 180 + i * 200))
            shadowOf(root).addChild(child)
        }
        val captured = ReadAccessibilityService().extractCapturedBlocks(root, visibleOnly = false, preserveSourceOrder = true)
        assertEquals(expected, trimBrowserFallbackBlocks(captured))
    }

    private val shortParagraphs = listOf(
        "The observations in the first report were independently checked by several teams working in different cities across the country.",
        "The spokesperson declined to comment.",
        "Die Unternehmenssprecherin widersprach ausdrücklich.",
        "Представитель отказался комментировать.",
        "Terms of the deal weren't disclosed.",
        "Privacy matters to everyone.",
        "Related research is underway.",
        "Comments were mixed.",
        "Shareholders overwhelmingly approved the merger.",
        "Subscriptions rose 12% in the quarter, the company said.",
        "More.", "Next.", "Save.", "Home.", "Back.", "Open.", "Close.",
        "事情并非如此。", "状況は変わった。", "هل هذا صحيح؟", "זה לא נכון.", "यह सच नहीं है।",
        "«Ce n'est pas vrai.»", "„So ist es nicht.“",
        "报告指出，市场仍在变化。", "วันนี้ อากาศดีมาก",
        "The investigators agreed to publish all the results and make their full set of measurements available at the end of the year."
    )

    @Test
    @Config(sdk = [28])
    fun chromeKeepsShortParagraphsInOrderWithoutNavigationLabels() {
        val root = accessibilityNode("")
        val labels = shortParagraphs.take(2) + listOf("More", "Next", "Privacy Policy", "Share!") + shortParagraphs.drop(2)
        labels.forEachIndexed { index, text ->
            val child = accessibilityNode(text, clickable = index in 2..5)
            child.setBoundsInScreen(Rect(20, 100 + index * 150, 950, 180 + index * 150))
            shadowOf(root).addChild(child)
        }
        val captured = ReadAccessibilityService().extractCapturedBlocks(root, visibleOnly = false, preserveSourceOrder = true)
        val cleaned = trimBrowserFallbackBlocks(captured)
        assertEquals(shortParagraphs, cleaned)
        val article = loader.loadFromPlainText(cleaned.joinToString("\n\n"), "Results", "https://example.org/results")
        assertEquals(shortParagraphs, article.blocks.map { it.text })
    }

    @Test
    fun htmlKeepsShortParagraphsAcrossScripts() {
        val body = shortParagraphs.joinToString("") { "<p>$it</p>" }
        val text = extract("<article>$body</article>")
        assertEquals(shortParagraphs, text.lines().dropWhile { it != shortParagraphs.first() })
    }

    @Test
    fun nestedContentIsReadOnceWithTheOriginalLink() {
        val document = loader.loadFromHtml("""
            <html><head><title>Field notes</title></head><body><article class="story-body">
              <p>${shortParagraphs.first()}</p>
              <ul><li>Start the experiment.<ul><li>Check the <a href="/protocol">original protocol</a> first.</li></ul></li></ul>
              <blockquote>Our notes follow.<blockquote><p>There was no change during the first week.</p></blockquote></blockquote>
              <p>${shortParagraphs.last()}</p>
            </article></body></html>
        """.trimIndent(), "https://example.org/notes")
        val text = document.blocks.joinToString(" ") { it.text }
        for (phrase in listOf("Start the experiment.", "Check the original protocol first.",
            "Our notes follow.", "There was no change during the first week.")) {
            assertEquals(text, 1, text.windowed(phrase.length).count { it == phrase })
        }
        assertEquals("https://example.org/protocol", document.blocks.flatMap { it.links }.single().url)
    }

    @Test
    fun inlineWordsAreNotClassifiedAsStandaloneControls() {
        for (container in listOf("class='story-body'", "data-testid='post-content'")) {
            val text = extract("""
                <article $container>
                  <p>The researchers <em class='emphasis'>like</em> the proposal and discuss its
                    <a class='social' data-testid='comments-reference' href='/comment'>comment</a>
                    in detail, explaining how to <a href='/save'>save</a> the evidence for future review.</p>
                  <p>The final assessment includes a <span class='highlight'>reply</span> and a <a href='/privacy'>privacy policy</a>
                    that protects the participants throughout the study.</p>
                  <div class='share-tools'><a href='/share'>Share</a><button>Copy link</button></div>
                </article>
            """.trimIndent())
            assertTrue(text, text.contains("researchers like the proposal and discuss its comment in detail"))
            assertTrue(text, text.contains("how to save the evidence"))
            assertTrue(text, text.contains("includes a reply and a privacy policy that protects"))
            assertFalse(text, text.contains("Copy link"))
        }
    }

    @Test
    fun substackKeepsParagraphsInsideSemanticWrappers() {
        val text = extract("""
            <article data-testid='post-content'><div class='body markup'>
              <p>The opening paragraph explains the scope of the investigation and introduces the researchers involved.</p>
              <section><p>The middle section includes <a href='/people'>Ada Lovelace</a> and her collaborators,
                whose experiments established the evidence for the final conclusion.</p></section>
              <p>The closing paragraph describes the remaining uncertainties and the planned replication work.</p>
            </div></article>
        """.trimIndent())
        assertTrue(text, text.contains("middle section includes Ada Lovelace and her collaborators"))
        assertTrue(text, text.indexOf("middle section") < text.indexOf("closing paragraph"))
    }

    @Test
    fun paragraphsWithSameLongOpeningKeepTheirDifferentConclusions() {
        val opening = "The researchers described the experiment in detail, including the sample selection, " +
            "the measurement procedure, the instruments used to record each result, and the independent " +
            "checks performed by collaborators before publishing the final analysis. "
        val text = extract("""
            <article data-testid='post-content'><div class='body markup'>
              <p>${opening}The first group found that treatment improved the outcome.</p>
              <p>${opening}The second group found that treatment made the outcome worse.</p>
            </div></article>
        """.trimIndent())
        assertTrue(text, text.contains("first group found that treatment improved"))
        assertTrue(text, text.contains("second group found that treatment made"))
    }

    @Test
    fun browserCaptureKeepsRepeatedLinkedNamesInDifferentSentences() {
        val result = mergeAccessibilityBlocks(listOf(
            node("Researchers consulted", 100, 20, 220),
            node("Ada Lovelace", 100, 225, 350, clickable = true),
            node("about the first experiment, which tested whether the measurements remained stable under repeated trials.", 100, 355, 950),
            node("The second investigation also involved", 400, 20, 390),
            node("Ada Lovelace", 400, 395, 520, clickable = true),
            node("because her earlier observations identified a problem with the calibration of the instruments used in the study.", 400, 525, 1050)
        ), preserveSourceOrder = true).joinToString("\n")
        assertTrue(result, result.contains("consulted Ada Lovelace about the first"))
        assertTrue(result, result.contains("involved Ada Lovelace because her earlier"))
    }

    @Test
    fun browserCaptureRemovesDuplicateExposureOfTheSameNode() {
        val paragraph = node(
            "This paragraph describes the outcome of a long investigation and should appear only once when the browser exposes the same node twice.",
            100, 20, 950
        )
        assertEquals(listOf(paragraph.text), mergeAccessibilityBlocks(
            listOf(paragraph, paragraph), preserveSourceOrder = true
        ))
    }

    @Test
    fun captureFromMiddleOfPageUsesFullSnapshotReadingOrder() {
        val fullArticle = listOf("Opening paragraph.", "Middle paragraph.", "Closing paragraph.")
        assertEquals(fullArticle, chooseAccessibilitySnapshotBlocks(
            visibleBlocks = listOf(fullArticle[1]), exposedBlocks = fullArticle
        ))
        assertEquals(listOf("Visible paragraph."), chooseAccessibilitySnapshotBlocks(
            visibleBlocks = listOf("Visible paragraph."), exposedBlocks = emptyList()
        ))
    }

    @Test
    @Config(sdk = [28])
    fun accessibilityParentKeepsSentenceWhenChildOnlyExposesTheLink() {
        val sentence = "The researchers consulted Ada Lovelace about the experiment and carefully recorded her observations before publishing the results."
        val parent = accessibilityNode(sentence)
        shadowOf(parent).addChild(accessibilityNode("Ada Lovelace", clickable = true))

        assertEquals(listOf(sentence), ReadAccessibilityService().extractCapturedBlocks(
            parent, visibleOnly = false, preserveSourceOrder = true
        ))
    }

    @Test
    @Config(sdk = [28])
    fun accessibilityParentAndIdenticalChildProduceOneParagraph() {
        val sentence = "The researchers recorded every observation and repeated the measurements before drawing conclusions about their investigation."
        val parent = accessibilityNode(sentence)
        shadowOf(parent).addChild(accessibilityNode(sentence))

        assertEquals(listOf(sentence), ReadAccessibilityService().extractCapturedBlocks(
            parent, visibleOnly = false, preserveSourceOrder = true
        ))
    }

    @Test
    fun longSubstackPostKeepsEveryParagraphInOrder() {
        val paragraphs = (1..200).map { index ->
            "Observation $index describes how the researchers collected the evidence, compared independent " +
                "measurements, and checked the instruments before drawing a conclusion about the results."
        }
        val html = "<article><div class='post-content' data-testid='post-content'><div class='body markup'>" +
            paragraphs.joinToString("") { "<p>$it</p>" } + "</div></div></article>"
        val times = mutableListOf<Long>()
        repeat(4) { iteration ->
            val start = System.nanoTime()
            val document = loader.loadFromHtml(html, "https://example.com/p/long-post")
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertEquals(paragraphs, document.blocks.map { it.text })
            if (iteration > 0) times += elapsedMs
        }
        println("SUBSTACK_200_PARAGRAPHS_MEDIAN_MS=${times.sorted()[times.size / 2]}")
    }

    @Test
    fun inlineContactUsLinkDoesNotTruncateTheArticle() {
        val text = extract("""
            <article>
              <p>The agency has declined to release the inspection reports, citing an ongoing review that began last spring.</p>
              <p>Do you work at the plant? You can <a href='/tips'>contact us</a> securely through the encrypted form.</p>
              <p>Former employees described a pattern of skipped maintenance that stretched back nearly a decade at the site.</p>
              <p>The company rewrote its privacy policy and terms of service in March after the first complaints arrived.</p>
              <p>Regulators said they would announce their findings before the end of the year, after interviewing staff.</p>
            </article>
        """.trimIndent())
        assertTrue(text, text.contains("You can contact us securely"))
        assertTrue(text, text.contains("Former employees described"))
        assertTrue(text, text.contains("rewrote its privacy policy and terms of service"))
        assertTrue(text, text.contains("Regulators said they would announce"))
    }

    @Test
    fun realFooterMenuAfterTheArticleIsStillRemoved() {
        val text = extract("""
            <article>
              <p>The agency has declined to release the inspection reports, citing an ongoing review that began last spring.</p>
              <p>Former employees described a pattern of skipped maintenance that stretched back nearly a decade at the site.</p>
              <p>Regulators said they would announce their findings before the end of the year, after interviewing staff.</p>
              <div class='links'><span>Contact Us</span> <span>Site Map</span> <span>Privacy Policy</span> <span>Terms of Service</span></div>
            </article>
        """.trimIndent())
        assertTrue(text, text.contains("Regulators said they would announce"))
        assertFalse(text, text.contains("Site Map"))
    }

    @Test
    fun shortSentencesAndSlugHeadingsAreKept() {
        val text = extract("""
            <article>
              <p>The analysts had predicted a strong quarter for the retailer and repeated the forecast all week long.</p>
              <p>They were wrong.</p>
              <h2 id='social-security'>Social Security</h2>
              <p>The program's trust fund is projected to run short in the next decade unless lawmakers act on revenue.</p>
              <p>Tourists snap photos of the cherry blossoms along the Tidal Basin every spring, crowding the paths.</p>
              <p>The New York Times sued OpenAI and Microsoft in December, accusing them of copyright infringement.</p>
            </article>
        """.trimIndent())
        assertTrue(text, text.contains("They were wrong."))
        assertTrue(text, text.contains("Social Security"))
        assertTrue(text, text.contains("Tourists snap photos"))
        assertTrue(text, text.contains("accusing them of copyright infringement"))
    }

    @Test
    fun nonLatinParagraphsAreKept() {
        val text = extract("""
            <article>
              <p>Президент подписал указ о новых мерах поддержки экономики и малого бизнеса в регионах.</p>
              <p>Министерство финансов сообщило, что программа начнёт действовать с первого числа следующего месяца.</p>
              <p>Эксперты считают, что эти меры помогут снизить инфляцию и укрепить доверие инвесторов к рынку.</p>
            </article>
        """.trimIndent())
        assertTrue(text, text.contains("Президент подписал указ"))
        assertTrue(text, text.contains("Министерство финансов"))
        assertTrue(text, text.contains("Эксперты считают"))
    }

    @Test
    fun substackHeadingsWithAnchorClassAreKept() {
        val text = extract("""
            <article data-testid='post-content'><div class='body markup'>
              <p>The opening paragraph explains the scope of the investigation and introduces the researchers involved.</p>
              <h2 class='header-anchor-post'>Why this matters</h2>
              <p>The closing paragraph describes the remaining uncertainties and the planned replication work.</p>
            </div></article>
        """.trimIndent())
        assertTrue(text, text.contains("Why this matters"))
        assertTrue(text, text.indexOf("Why this matters") < text.indexOf("closing paragraph"))
    }

    private fun extract(body: String): String = loader.loadFromHtml(
        "<html><head><title>Research report</title></head><body>$body</body></html>",
        "https://example.com/p/report"
    ).blocks.joinToString("\n") { it.text }

    private fun node(text: String, top: Int, left: Int, right: Int, clickable: Boolean = false) =
        AccessibilityTextBlock(text, top, left, top + 40, right, false, clickable,
            "android.widget.TextView", "com.android.chrome")

    private fun accessibilityNode(value: String, clickable: Boolean = false): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain().apply {
            text = value
            packageName = "com.android.chrome"
            className = "android.widget.TextView"
            isVisibleToUser = true
            isClickable = clickable
            setBoundsInScreen(Rect(20, 100, 950, 180))
        }
}
