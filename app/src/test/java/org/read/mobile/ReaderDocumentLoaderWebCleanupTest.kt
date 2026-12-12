package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderDocumentLoaderWebCleanupTest {

    @Test
    fun loadFromHtml_stripsShareCommentsAndSiteInfoChrome() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <div class="safeframe-container">
                    <p>Safeframe Container</p>
                  </div>
                  <div class="share-tools" aria-label="share tools">
                    <p>Share</p>
                    <p>Copy link</p>
                  </div>
                  <div class="comments-panel" aria-label="comments">
                    <h2>Comments</h2>
                    <p>Leave a comment</p>
                  </div>
                  <div class="site-info">
                    <p>Privacy Policy Terms of Service Contact Us Accessibility</p>
                  </div>
                  <p>This is the first real paragraph of the article with enough substance to keep.</p>
                  <p>This is the second real paragraph of the article and it should also remain.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text.lowercase() }

        assertTrue(joinedBody.contains("first real paragraph"))
        assertTrue(joinedBody.contains("second real paragraph"))
        assertFalse(joinedBody.contains("share"))
        assertFalse(joinedBody.contains("copy link"))
        assertFalse(joinedBody.contains("safeframe container"))
        assertFalse(joinedBody.contains("leave a comment"))
        assertFalse(joinedBody.contains("privacy policy"))
    }

    @Test
    fun loadFromHtml_keepsLongformParagraphsOver1200Chars() {
        val longParagraph = buildString {
            append("The negotiations stretched across three administrations and touched nearly every ministry in the capital. ")
            while (length < 1500) {
                append("Diplomats who attended the sessions described a process that lurched between optimism and collapse, with each side convinced the other would blink first. ")
            }
        }.trim()
        val html = """
            <html>
              <head><title>Longform example</title></head>
              <body>
                <article>
                  <p>The opening paragraph sets the scene with enough substance to be kept by the extractor.</p>
                  <p>$longParagraph</p>
                  <p>The closing paragraph wraps up the narrative and should also remain in the output.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/longform")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("negotiations stretched across three administrations"))
        assertTrue(joinedBody.contains("lurched between optimism and collapse"))
        assertTrue(joinedBody.contains("closing paragraph wraps up the narrative"))
    }

    @Test
    fun loadFromHtml_keepsPublisherNamesInProseOnOtherSources() {
        val html = """
            <html>
              <head><title>Media business news</title></head>
              <body>
                <article>
                  <p>Bloomberg reported on Friday that the company plans to cut a thousand jobs across its divisions.</p>
                  <p>Shares rose after the results were first reported by The Wall Street Journal</p>
                  <p>The move follows sustained pressure from activist investors, people familiar with the matter said.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://www.nytimes.com/2026/07/04/business/example.html")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Bloomberg reported on Friday"))
        assertTrue(joinedBody.contains("first reported by The Wall Street Journal"))
        assertTrue(joinedBody.contains("sustained pressure from activist investors"))
    }

    @Test
    fun loadFromHtml_skipsMidArticleCreditsWithoutTruncatingRemainder() {
        val html = """
            <html>
              <head><title>Interactive feature</title></head>
              <body>
                <article>
                  <p>The first chapter of the feature describes the flood and the days that followed it.</p>
                  <p>Reporting was contributed by Julie Tate, John Smith and Maria Lopez in Washington.</p>
                  <p>The second chapter of the feature follows the rebuilding effort through the winter months.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/interactive")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("first chapter of the feature"))
        assertTrue(joinedBody.contains("second chapter of the feature"))
        assertFalse(joinedBody.contains("Reporting was contributed by"))
    }

    @Test
    fun loadFromHtml_keepsProseStartingWithSubscriptionsAndCredit() {
        val html = """
            <html>
              <head><title>Streaming business</title></head>
              <body>
                <article>
                  <p>Subscriptions to streaming services fell eight percent in the second quarter of the year.</p>
                  <p>Analysts blamed password-sharing crackdowns for most of the decline in the quarter.</p>
                  <p>Credit rating agencies warned that corporate defaults could rise sharply this year.</p>
                  <p>Image recognition systems have improved dramatically over the past five years of research.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/streaming")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Subscriptions to streaming services fell"))
        assertTrue(joinedBody.contains("Analysts blamed password-sharing crackdowns"))
        assertTrue(joinedBody.contains("Credit rating agencies warned"))
        assertTrue(joinedBody.contains("Image recognition systems have improved"))
    }

    @Test
    fun loadFromHtml_stripsLooseSocialCaptionAndStopsBeforeCommentThread() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>
                    This is the first real paragraph of the article with enough substance to keep as readable body text.
                  </p>
                  <p class="caption">A person walking near a building. Photo by Jane Doe / Getty Images</p>
                  <div>Like (19)</div>
                  <div>19 Likes</div>
                  <div>4 Restacks</div>
                  <div>View comments (4)</div>
                  <p>
                    This is the second real paragraph of the article, and it should remain after the loose controls are stripped.
                  </p>
                  <div>Select discussion type</div>
                  <h2>Discussion about this post</h2>
                  <p>
                    This reader must not include this comment paragraph even though it is long and sentence-like enough
                    to otherwise pass the normal paragraph filters.
                  </p>
                  <div>Post preview for Too Much Information</div>
                  <div>Start your Substack</div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text.lowercase() }

        assertTrue(joinedBody.contains("first real paragraph"))
        assertTrue(joinedBody.contains("second real paragraph"))
        assertFalse(joinedBody.contains("getty images"))
        assertFalse(joinedBody.contains("like (19)"))
        assertFalse(joinedBody.contains("19 likes"))
        assertFalse(joinedBody.contains("4 restacks"))
        assertFalse(joinedBody.contains("view comments"))
        assertFalse(joinedBody.contains("select discussion type"))
        assertFalse(joinedBody.contains("reader must not include this comment"))
        assertFalse(joinedBody.contains("post preview"))
        assertFalse(joinedBody.contains("start your substack"))
    }

    @Test
    fun loadFromHtml_stripsMidArticleWidgetsWithoutStoppingArticle() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>
                    This is the first real article paragraph with enough sentence-like detail to count as body text.
                  </p>
                  <div class="share-tools">Share this article Copy link Save</div>
                  <div>View comments (8)</div>
                  <div>Post preview for Another Article</div>
                  <p>
                    This is the second real article paragraph, and it must remain because the social widget was inline.
                  </p>
                  <p>
                    This third real paragraph remains too, proving that cleanup skipped the widget rather than stopping.
                  </p>
                  <div>Contact Us Site Map Subscriptions Canada SKIP ADVERTISEMENT</div>
                  <p>
                    This footer-adjacent duplicate paragraph should not survive after the true footer starts.
                  </p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text.lowercase() }

        assertTrue(joinedBody.contains("first real article paragraph"))
        assertTrue(joinedBody.contains("second real article paragraph"))
        assertTrue(joinedBody.contains("third real paragraph remains"))
        assertFalse(joinedBody.contains("share this article"))
        assertFalse(joinedBody.contains("view comments"))
        assertFalse(joinedBody.contains("post preview"))
        assertFalse(joinedBody.contains("footer-adjacent duplicate"))
    }

    @Test
    fun loadFromHtml_economistStopsAtBlackBoxMarker() {
        val html = """
            <html>
              <head><title>Example Economist article</title></head>
              <body>
                <article class="article__body">
                  <p>
                    This is the first real Economist paragraph with enough substance to keep in the reader output.
                  </p>
                  <p>
                    This is the second real Economist paragraph, still part of the story before the visual end marker.
                  </p>
                  <div>&#9632;</div>
                  <p>
                    This text appears after the black rectangle and should not be included in the Economist reader view.
                  </p>
                  <h2>More from The Economist</h2>
                  <p>
                    Another related-link paragraph after the terminal marker should be dropped as well.
                  </p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(
            html,
            sourceLabel = "https://www.economist.com/finance-and-economics/example-article"
        )
        val joinedBody = document.blocks.joinToString("\n") { it.text.lowercase() }

        assertTrue(joinedBody.contains("first real economist paragraph"))
        assertTrue(joinedBody.contains("second real economist paragraph"))
        assertFalse(joinedBody.contains("after the black rectangle"))
        assertFalse(joinedBody.contains("more from the economist"))
        assertFalse(joinedBody.contains("related-link paragraph"))
    }

    @Test
    fun loadFromHtml_nonEconomistDoesNotStopAtBlackBoxMarker() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>This is the first real paragraph before a decorative square marker.</p>
                  <div>&#9632;</div>
                  <p>This is the second real paragraph after the square, and non-Economist pages should keep it.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text.lowercase() }

        assertTrue(joinedBody.contains("first real paragraph"))
        assertTrue(joinedBody.contains("second real paragraph after the square"))
    }
    @Test
    fun loadFromHtml_preservesInlineLinkedTextInsideParagraphs() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>
                    529 plans have expanded beyond higher education. They can be used to cover room and board,
                    trade schools, professional licensing, K-12 education and student-loan repayment.
                    Up to $35,000 of 529 money can also be rolled into a
                    <a href="/explainers/roth-ira" role="button">Roth IRA</a>,
                    subject to limitations. Tax benefits vary by state.
                  </p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("rolled into a Roth IRA, subject to limitations"))
    }

    @Test
    fun loadFromHtml_preservesLinkedBodyTextInsideCommentaryContainer() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="commentary-body">
                  <p>
                    The company said the provision would also cover workers who choose a
                    <a href="/benefits/flexible-plan">flexible retirement option</a>
                    during the first enrollment window.
                  </p>
                  <p>
                    A second paragraph remains here so the extractor still sees this as normal article content.
                  </p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("flexible retirement option"))
        assertTrue(joinedBody.contains("A second paragraph remains here"))
    }

    @Test
    fun loadFromHtml_stripsInlineShareButtonsFromOtherwiseValidParagraph() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>
                    Researchers say the latest model behavior still needs careful evaluation before it is used in
                    classrooms and public institutions.
                    <span class="share-tools">
                      <a href="/share/facebook">Share</a>
                      <button type="button">Copy link</button>
                      <button type="button">Print</button>
                    </span>
                    They added that the results should be reproduced across multiple labs before any broader rollout.
                  </p>
                  <p>
                    A second paragraph remains in place so the loader still treats the page as ordinary article prose.
                  </p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Researchers say the latest model behavior still needs careful evaluation"))
        assertTrue(joinedBody.contains("They added that the results should be reproduced across multiple labs"))
        assertTrue(joinedBody.contains("A second paragraph remains in place"))
        assertFalse(joinedBody.contains("Share"))
        assertFalse(joinedBody.contains("Copy link"))
        assertFalse(joinedBody.contains("Print"))
    }

    @Test
    fun loadFromHtml_preservesLinkHeavyArticleProseWithNamedInlineAnchors() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <div class="article-paragraph">
                    <a href="/people/terence-tao">Terence Tao</a>,
                    <a href="/companies/openai">OpenAI</a>,
                    <a href="/companies/google-deepmind">Google DeepMind</a>,
                    and <a href="/products/alphaevolve">AlphaEvolve</a>
                    all appear in this sentence because the publisher links nearly every proper name, but the block is
                    still real article prose and should survive extraction intact.
                  </div>
                  <div class="article-paragraph">
                    A second article paragraph remains here so the loader continues to see the page as normal long-form
                    content rather than treating it as a navigation or related-links rail.
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Terence Tao"))
        assertTrue(joinedBody.contains("OpenAI"))
        assertTrue(joinedBody.contains("Google DeepMind"))
        assertTrue(joinedBody.contains("AlphaEvolve"))
        assertTrue(joinedBody.contains("still real article prose and should survive extraction intact"))
        assertTrue(joinedBody.contains("second article paragraph remains here"))
    }

    @Test
    fun loadFromHtml_preservesNytStyleLinkHeavyBodyParagraphs() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <main class="story-body">
                  <div data-testid="paragraph">
                    <a href="/2026/04/25/science/research-awards.html">
                      Last year, the foundation terminated hundreds of active research awards in layoffs or forced retirements
                    </a>,
                    officials said after the announcement.
                  </div>
                  <div data-testid="paragraph">
                    National Science Board members worry that their firing, along with the threat of funding cuts, could
                    have wide-ranging national consequences for universities and laboratories.
                  </div>
                  <div class="related-links">
                    <a href="/section/politics">Trump Administration</a>
                    <a href="/section/us">U.S.</a>
                    <a href="/section/science">Science</a>
                  </div>
                </main>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://www.nytimes.com/2026/04/25/example.html")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("terminated hundreds of active research awards in layoffs or forced retirements"))
        assertTrue(joinedBody.contains("officials said after the announcement"))
        assertTrue(joinedBody.contains("National Science Board members worry"))
        assertFalse(joinedBody.contains("Trump Administration U.S. Science"))
    }

    @Test
    fun loadFromHtml_extractsParagraphLikeDivBlocks() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <div class="article-paragraph">
                    This is the first article paragraph rendered in a div rather than a p tag, and it still has enough
                    substance to be treated as real reading content for the document loader.
                  </div>
                  <div class="article-paragraph">
                    This is the second article paragraph rendered in the same div-based structure, and it should also
                    survive extraction instead of disappearing from the reading view.
                  </div>
                  <div class="article-paragraph">
                    This is the third article paragraph, which gives the loader enough body text to treat the article
                    as complete even though the publisher did not use semantic paragraph tags.
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val paragraphTexts = document.blocks
            .filter { it.type == ReaderBlockType.Paragraph }
            .map { it.text }

        assertEquals(listOf(
            "This is the first article paragraph rendered in a div rather than a p tag, and it still has enough substance to be treated as real reading content for the document loader.",
            "This is the second article paragraph rendered in the same div-based structure, and it should also survive extraction instead of disappearing from the reading view.",
            "This is the third article paragraph, which gives the loader enough body text to treat the article as complete even though the publisher did not use semantic paragraph tags."
        ), paragraphTexts)
    }

    @Test
    fun loadFromHtml_usesSentenceFallbackWhenOnlySmallSliceWasExtracted() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                <article class="story-body">
                  <p>This is the short opening paragraph that was already being extracted correctly by the loader.</p>
                  <div class="article-paragraph">
                    This is the much longer second paragraph, but it is stored in a div and used to be missed by the
                    extractor, leaving the document looking much shorter than the original page.
                  </div>
                  <div class="article-paragraph">
                    This is the third substantive paragraph, which should also make it into the reading document even
                    when the publisher mixes p tags and div tags inside the same article body.
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("short opening paragraph"))
        assertTrue(joinedBody.contains("much longer second paragraph"))
        assertTrue(joinedBody.contains("third substantive paragraph"))
    }

    @Test
    fun loadFromHtml_extractsSubstackParagraphDivsFromModernPostContentContainer() {
        val html = """
            <html>
              <head><title>Example Substack post</title></head>
              <body>
                <article>
                  <div data-testid="post-content">
                    <div class="body markup">
                      <div>
                        This is the first Substack paragraph rendered as a div inside the modern post-content container,
                        and it should be treated as normal reading content rather than silently skipped by the loader.
                      </div>
                      <div>
                        This is the second Substack paragraph in the same div-based structure, which previously risked
                        disappearing because the dedicated extractor only appended p tags and recursed through divs.
                      </div>
                      <div>
                        This is the third substantive paragraph, giving the extractor enough body text to recognize the
                        post as complete even when Substack uses paragraph divs instead of semantic paragraph tags.
                      </div>
                    </div>
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.substack.com/p/test-post")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("first Substack paragraph rendered as a div"))
        assertTrue(joinedBody.contains("second Substack paragraph in the same div-based structure"))
        assertTrue(joinedBody.contains("third substantive paragraph"))
    }

    @Test
    fun loadFromHtml_stripsSubstackAuthorAndRecommendationWidgetsBetweenParagraphs() {
        val html = """
            <html>
              <head><title>Example Substack post</title></head>
              <body>
                <article>
                  <div data-testid="post-content">
                    <div class="body markup">
                      <div>
                        This is the first real article paragraph about argument mapping, and it should remain readable
                        before a subscription widget is encountered.
                      </div>
                      <div class="subscription-widget">
                        By Scott Alexander P(A|B) = [P(A)*P(B|A)]/P(B), all the rest is commentary.
                        Nicholas Decker's avatar Misha Belkin's avatar Tabs Top Latest Substack Scott Alexander
                        Ready for more?
                      </div>
                      <div>
                        This is the second real article paragraph after the widget, and it should not be discarded merely
                        because the Substack recommendation card appeared between article sections.
                      </div>
                    </div>
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://www.astralcodexten.com/p/test-post")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("first real article paragraph about argument mapping"))
        assertTrue(joinedBody.contains("second real article paragraph after the widget"))
        assertFalse(joinedBody.contains("all the rest is commentary"))
        assertFalse(joinedBody.contains("avatar"))
        assertFalse(joinedBody.contains("Ready for more"))
    }

    @Test
    fun loadFromHtml_extractsSubstackPostContentMarkupContainer() {
        val html = """
            <html>
              <head><title>Example Substack post</title></head>
              <body>
                <div class="post-content">
                  <div class="markup">
                    <p>This is the first Substack paragraph inside a post-content markup container, and it should remain readable after extraction.</p>
                    <p>This is the second Substack paragraph in the same container, confirming that we still handle the non data-testid shape correctly.</p>
                    <p>This is the third paragraph, giving the loader enough body text to treat the page as a full Substack article.</p>
                  </div>
                </div>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.substack.com/p/post-content-markup")
        assertEquals(listOf(
            "This is the first Substack paragraph inside a post-content markup container, and it should remain readable after extraction.",
            "This is the second Substack paragraph in the same container, confirming that we still handle the non data-testid shape correctly.",
            "This is the third paragraph, giving the loader enough body text to treat the page as a full Substack article."
        ), document.blocks.filter { it.type == ReaderBlockType.Paragraph }.map { it.text })
    }

    @Test
    fun loadFromHtml_extractsShortCustomDomainSubstackPost() {
        val html = """
            <html>
              <head><title>Popular by Design</title></head>
              <body>
                <article>
                  <div class="available-content">
                    <div class="body markup">
                      <div>
                        <a href="https://example.com/person">Linked name</a> should remain in the extracted text even when
                        the Substack post is short and hosted on a custom domain.
                      </div>
                      <div>
                        A second compact paragraph should still be enough for the dedicated Substack path instead of
                        falling back to the generic extractor and dropping the body.
                      </div>
                    </div>
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://www.popularbydesign.org/p/test-post")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Linked name should remain in the extracted text"))
        assertTrue(joinedBody.contains("the Substack post is short and hosted on a custom domain"))
        assertTrue(joinedBody.contains("A second compact paragraph should still be enough"))
    }

    @Test
    fun loadFromHtml_fallbackPathStripsLeadingCopyrightPrefix() {
        val html = """
            <html>
              <head><title>Example article</title></head>
              <body>
                Copyright ©2026 Dow Jones & Company, Inc. All Rights Reserved.
                87990cbe856818d5eddac44c7b1cdeb8 The Wall Street Journal
                Markets were rattled by the overnight announcement, but traders recovered some confidence by midday as more details emerged.
              </body>
            </html>
        """.trimIndent()

        val loader = ReaderDocumentLoader(RuntimeEnvironment.getApplication())
        val document = loader.loadFromHtml(html, sourceLabel = "https://example.com/article")
        val joinedBody = document.blocks.joinToString("\n") { it.text }

        assertTrue(joinedBody.contains("Markets were rattled by the overnight announcement"))
        assertFalse(joinedBody.contains("All Rights Reserved"))
        assertFalse(joinedBody.contains("Wall Street Journal"))
    }
}
