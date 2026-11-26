package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAccessibilityServiceTest {

    @Test
    fun playNowRequiresTheVisiblePageEvenWhenAnotherArticleIsSpeaking() {
        val state = PlaybackUiState(
            currentDocumentId = "https://example.org/article-a", isSpeaking = true, hasSegments = true
        )
        for (url in listOf("https://example.org/article-b", null, "", "https://example.org/article-a#/story-b")) {
            assertFalse(shouldReusePlaybackForCapture(CaptureMode.PLAY_NOW, state, url))
            assertTrue(shouldReusePlaybackForCapture(CaptureMode.OPEN, state, url))
        }
        assertTrue(shouldReusePlaybackForCapture(CaptureMode.PLAY_NOW, state, state.currentDocumentId))
        assertFalse(shouldReusePlaybackForCapture(CaptureMode.PLAY_LATER, state, state.currentDocumentId))
        assertFalse(shouldReusePlaybackForCapture(CaptureMode.PLAY_NOW, state.copy(hasSegments = false), state.currentDocumentId))
    }

    @Test
    fun shouldResumeExistingReaderSession_resumesSpeakingLoadedDocument() {
        assertTrue(
            shouldResumeExistingReaderSession(
                PlaybackUiState(
                    currentDocumentId = "read-capture://article/1",
                    isSpeaking = true,
                    hasSegments = true
                )
            )
        )
    }

    @Test
    fun shouldResumeExistingReaderSession_doesNotResumeStoppedNonPdfSession() {
        assertFalse(
            shouldResumeExistingReaderSession(
                PlaybackUiState(
                    currentDocumentId = "read-capture://article/1",
                    isSpeaking = false,
                    hasSegments = true
                )
            )
        )
    }

    @Test
    fun shouldResumeExistingReaderSession_doesNotResumePausedPdfSessionByItself() {
        assertFalse(
            shouldResumeExistingReaderSession(
                PlaybackUiState(
                    currentDocumentId = "https://arxiv.org/pdf/2603.26524",
                    isSpeaking = false,
                    hasSegments = true
                )
            )
        )
    }

    @Test
    fun looksLikePdfSessionDocumentId_matchesPdfSources() {
        assertTrue(looksLikePdfSessionDocumentId("https://arxiv.org/pdf/2603.26524"))
        assertTrue(looksLikePdfSessionDocumentId("https://example.com/paper.pdf"))
        assertTrue(looksLikePdfSessionDocumentId("content://org.read.mobile/cache/paper"))
        assertTrue(looksLikePdfSessionDocumentId("file:///storage/emulated/0/Download/paper.pdf"))
        assertFalse(looksLikePdfSessionDocumentId("https://example.com/article"))
    }

    @Test
    fun looksLikeBrowserOpenableUrl_matchesHttpPages() {
        assertTrue(looksLikeBrowserOpenableUrl("https://example.com/article"))
        assertTrue(looksLikeBrowserOpenableUrl("http://example.com/paper.pdf"))
        assertFalse(looksLikeBrowserOpenableUrl("content://org.read.mobile/cache/paper"))
        assertFalse(looksLikeBrowserOpenableUrl("read-capture://article/1"))
    }

    @Test
    fun looksLikeBrowserPackage_matchesCommonBrowsers() {
        assertTrue(looksLikeBrowserPackage("com.android.chrome"))
        assertTrue(looksLikeBrowserPackage("org.mozilla.firefox"))
        assertTrue(looksLikeBrowserPackage("com.microsoft.emmx"))
        assertFalse(looksLikeBrowserPackage("org.read.mobile"))
        assertTrue(looksLikeBrowserPackage("com.sec.android.app.sbrowser"))
        assertTrue(looksLikeBrowserPackage("com.brave.browser"))
        assertFalse(looksLikeBrowserPackage("com.example.knowledgebase"))
        assertFalse(looksLikeBrowserPackage("org.cooperative.bank"))
    }

    @Test
    fun resolveRecentTrackedBrowserUrl_returnsRecentSamePackageUrl() {
        val tracked = TrackedBrowserUrl(
            packageName = "com.android.chrome",
            url = "https://www.wsj.com/tech/ai/story",
            capturedAtMs = 10_000L,
            pageSignature = "current article title"
        )

        val resolved = resolveRecentTrackedBrowserUrl(
            activePackageName = "com.android.chrome",
            trackedBrowserUrl = tracked,
            nowMs = 12_000L,
            maxAgeMs = 5_000L,
            currentPageSignature = "current article title"
        )

        assertEquals("https://www.wsj.com/tech/ai/story", resolved)
    }

    @Test
    fun resolveRecentTrackedBrowserUrl_rejectsExpiredOrMismatchedPackage() {
        val tracked = TrackedBrowserUrl(
            packageName = "com.android.chrome",
            url = "https://www.wsj.com/tech/ai/story",
            capturedAtMs = 10_000L,
            pageSignature = "current article title"
        )

        assertEquals(
            null,
            resolveRecentTrackedBrowserUrl(
                activePackageName = "org.mozilla.firefox",
                trackedBrowserUrl = tracked,
                nowMs = 12_000L,
                maxAgeMs = 5_000L,
                currentPageSignature = "current article title"
            )
        )
        assertEquals(
            null,
            resolveRecentTrackedBrowserUrl(
                activePackageName = "com.android.chrome",
                trackedBrowserUrl = tracked,
                nowMs = 20_500L,
                maxAgeMs = 5_000L,
                currentPageSignature = "current article title"
            )
        )
    }

    @Test
    fun resolveRecentTrackedBrowserUrl_rejectsMismatchedPageSignature() {
        val tracked = TrackedBrowserUrl(
            packageName = "com.android.chrome",
            url = "https://www.wsj.com/tech/ai/story",
            capturedAtMs = 10_000L,
            pageSignature = "old article title"
        )

        assertEquals(
            null,
            resolveRecentTrackedBrowserUrl(
                activePackageName = "com.android.chrome",
                trackedBrowserUrl = tracked,
                nowMs = 12_000L,
                maxAgeMs = 5_000L,
                currentPageSignature = "new article title"
            )
        )
    }

    @Test
    fun shouldPreferCapturedBrowserPage_prefersReadableBrowserArticles() {
        assertTrue(
            shouldPreferCapturedBrowserPage(
                activePackageName = "com.android.chrome",
                currentUrl = "https://www.wsj.com/tech/ai/story",
                combinedBlockCount = 4,
                combinedChars = 900
            )
        )
    }

    @Test
    fun shouldPreferCapturedBrowserPage_usesSubstantialCapturesOnAnyHost() {
        assertTrue(
            shouldPreferCapturedBrowserPage(
                activePackageName = "com.android.chrome",
                currentUrl = "https://www.argmin.net/p/engineering-architecture-a-syllabus",
                combinedBlockCount = 8,
                combinedChars = 3200
            )
        )
    }

    @Test
    fun shouldPreferCapturedBrowserPage_skipsSparseCapturesPdfsAndNonBrowsers() {
        assertFalse(
            shouldPreferCapturedBrowserPage(
                activePackageName = "com.android.chrome",
                currentUrl = "https://www.argmin.net/p/engineering-architecture-a-syllabus",
                combinedBlockCount = 4,
                combinedChars = 900
            )
        )
        assertFalse(
            shouldPreferCapturedBrowserPage(
                activePackageName = "com.android.chrome",
                currentUrl = "https://example.com/paper.pdf",
                combinedBlockCount = 6,
                combinedChars = 1200
            )
        )
        assertFalse(
            shouldPreferCapturedBrowserPage(
                activePackageName = "com.android.chrome",
                currentUrl = "https://www.wsj.com/tech/ai/story",
                combinedBlockCount = 1,
                combinedChars = 120
            )
        )
    }

    @Test
    fun shouldAttemptAccessibilityAutoScroll_keepsScrollingBrowsersUntilCaptureIsLarge() {
        assertTrue(
            shouldAttemptAccessibilityAutoScroll(
                activePackageName = "com.android.chrome",
                hasScrollTarget = true,
                combinedBlockCount = 5,
                combinedChars = 1800,
                alreadyExposedEnough = true
            )
        )
        assertFalse(
            shouldAttemptAccessibilityAutoScroll(
                activePackageName = "com.android.chrome",
                hasScrollTarget = true,
                combinedBlockCount = 15,
                combinedChars = 8200,
                alreadyExposedEnough = true
            )
        )
    }

    @Test
    fun shouldUseExposedAccessibilityBlocks_harvestsExposedTreeEverywhere() {
        // WSJ/NYT previously captured visible-only text, which produced
        // first-screen stubs whenever Chrome exposed no scroll target.
        assertTrue(
            shouldUseExposedAccessibilityBlocks(
                activePackageName = "com.android.chrome",
                sourceLabel = "https://www.wsj.com/tech/ai/story"
            )
        )
        assertTrue(
            shouldUseExposedAccessibilityBlocks(
                activePackageName = "com.android.chrome",
                sourceLabel = "https://www.argmin.net/p/engineering-architecture-a-syllabus"
            )
        )
        assertTrue(
            shouldUseExposedAccessibilityBlocks(
                activePackageName = "com.android.chrome",
                sourceLabel = "https://example.com/paper.pdf"
            )
        )
        assertTrue(
            shouldUseExposedAccessibilityBlocks(
                activePackageName = "org.read.mobile",
                sourceLabel = "https://example.com/paper.pdf"
            )
        )
    }

    @Test
    fun normalizeAccessibilityUrlCandidate_extractsPdfUrlFromAddressBarText() {
        assertEquals(
            listOf("https://arxiv.org/pdf/2603.26524"),
            normalizeAccessibilityUrlCandidate("https://arxiv.org/pdf/2603.26524")
        )
        assertEquals(
            listOf("https://arxiv.org/pdf/2603.26524"),
            normalizeAccessibilityUrlCandidate("arxiv.org/pdf/2603.26524")
        )
    }

    @Test
    fun normalizeAccessibilityUrlCandidate_extractsArticleUrlFromAddressBarText() {
        assertEquals(
            listOf("https://example.com/news/story"),
            normalizeAccessibilityUrlCandidate("https://example.com/news/story")
        )
        assertEquals(
            listOf("https://example.com/news/story"),
            normalizeAccessibilityUrlCandidate("example.com/news/story")
        )
    }

    @Test
    fun normalizeBrowserPageSignature_rejectsUrlsAndKeepsTitles() {
        assertEquals("sample article title by jane doe", normalizeBrowserPageSignature("Sample Article Title - by Jane Doe"))
        assertEquals(null, normalizeBrowserPageSignature("https://example.com/news/story"))
        assertEquals(null, normalizeBrowserPageSignature("Subscribe"))
    }

    @Test
    fun chooseBestAccessibilityUrlCandidate_prefersAddressBarSignal() {
        val chosen = chooseBestAccessibilityUrlCandidate(
            listOf(
                AccessibilityUrlCandidate(
                    url = "https://example.com/related-link",
                    score = 1
                ),
                AccessibilityUrlCandidate(
                    url = "https://example.com/current-article",
                    score = 8
                )
            )
        )

        assertEquals("https://example.com/current-article", chosen)
    }

    @Test
    fun chooseBestAccessibilityPdfUrlCandidate_prefersAddressBarSignal() {
        val chosen = chooseBestAccessibilityPdfUrlCandidate(
            listOf(
                AccessibilityUrlCandidate(
                    url = "https://example.com/article-about-a-paper",
                    score = 1
                ),
                AccessibilityUrlCandidate(
                    url = "https://arxiv.org/pdf/2603.26524",
                    score = 8
                ),
                AccessibilityUrlCandidate(
                    url = "https://arxiv.org/pdf/2603.26524",
                    score = 3
                )
            )
        )

        assertEquals("https://arxiv.org/pdf/2603.26524", chosen)
    }

    @Test
    fun chooseBestAccessibilityPdfUrlCandidate_handlesTwoPageBrowserNoise() {
        val chosen = chooseBestAccessibilityPdfUrlCandidate(
            listOf(
                AccessibilityUrlCandidate(
                    url = "https://arxiv.org/pdf/2603.26524#page=2",
                    score = 8
                ),
                AccessibilityUrlCandidate(
                    url = "https://arxiv.org/pdf/2603.26524",
                    score = 6
                )
            )
        )

        assertEquals("https://arxiv.org/pdf/2603.26524#page=2", chosen)
    }

    @Test
    fun resolveAccessibilityNodeTextCandidate_uses_content_description_when_text_is_blank() {
        val candidate = resolveAccessibilityNodeTextCandidate(
            rawText = "",
            rawContentDescription = "a systems architecture researcher"
        )

        requireNotNull(candidate)
        assertEquals("a systems architecture researcher", candidate.text)
        assertTrue(candidate.fromContentDescription)
    }

    @Test
    fun resolveAccessibilityNodeTextCandidate_rejects_urlish_content_description_fallback() {
        val candidate = resolveAccessibilityNodeTextCandidate(
            rawText = null,
            rawContentDescription = "https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fexample"
        )

        assertEquals(null, candidate)
    }

    @Test
    fun shouldResumeExistingReaderSession_requiresLoadedDocument() {
        assertFalse(
            shouldResumeExistingReaderSession(
                PlaybackUiState(
                    currentDocumentId = null,
                    isSpeaking = true,
                    hasSegments = true
                )
            )
        )
    }

    @Test
    fun shouldReopenReaderForCurrentPdfUrl_reopensSamePausedPdfDocument() {
        assertTrue(
            shouldReopenReaderForCurrentPdfUrl(
                state = PlaybackUiState(
                    currentDocumentId = "https://arxiv.org/pdf/2603.26524",
                    isSpeaking = false,
                    hasSegments = true
                ),
                currentPdfUrl = "https://arxiv.org/pdf/2603.26524#page=2"
            )
        )
    }

    @Test
    fun shouldReopenReaderForCurrentPdfUrl_doesNotReopenDifferentPausedPdfDocument() {
        assertFalse(
            shouldReopenReaderForCurrentPdfUrl(
                state = PlaybackUiState(
                    currentDocumentId = "https://arxiv.org/pdf/2603.26524",
                    isSpeaking = false,
                    hasSegments = true
                ),
                currentPdfUrl = "https://arxiv.org/pdf/2604.12345"
            )
        )
    }

    @Test
    fun shouldReopenReaderForCurrentPdfUrl_alwaysReopensWhileSpeaking() {
        assertTrue(
            shouldReopenReaderForCurrentPdfUrl(
                state = PlaybackUiState(
                    currentDocumentId = "https://arxiv.org/pdf/2603.26524",
                    isSpeaking = true,
                    hasSegments = true
                ),
                currentPdfUrl = "https://arxiv.org/pdf/2604.12345"
            )
        )
    }

    @Test
    fun shouldReopenReaderForCurrentUrl_reopensSamePausedWebDocument() {
        assertTrue(
            shouldReusePlaybackForCapture(
                mode = CaptureMode.OPEN,
                state = PlaybackUiState(
                    currentDocumentId = "https://example.com/news/story",
                    isSpeaking = false,
                    hasSegments = true
                ),
                currentUrl = "https://example.com/news/story#comments"
            )
        )
    }

    @Test
    fun shouldReopenReaderForCurrentUrl_doesNotReopenDifferentPausedWebDocument() {
        assertFalse(
            shouldReusePlaybackForCapture(
                mode = CaptureMode.OPEN,
                state = PlaybackUiState(
                    currentDocumentId = "https://example.com/news/story",
                    isSpeaking = false,
                    hasSegments = true
                ),
                currentUrl = "https://example.com/other-story"
            )
        )
    }

    @Test
    fun mergeAccessibilityBlocks_joinsWrappedLinesIntoParagraphs() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "This is a para-", top = 10, left = 20, bottom = 30),
                block(text = "graph that should read smoothly.", top = 33, left = 20, bottom = 54),
                block(text = "A new paragraph starts here.", top = 88, left = 20, bottom = 108)
            )
        )

        assertEquals(
            listOf(
                "This is a paragraph that should read smoothly.",
                "A new paragraph starts here."
            ),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_filtersShortClickableUiNoise() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "Back", top = 0, left = 0, bottom = 12, isClickable = true),
                block(text = "Share", top = 0, left = 70, bottom = 12, isClickable = true),
                block(text = "This is the article paragraph we want to keep intact.", top = 40, left = 18, bottom = 70)
            )
        )

        assertEquals(listOf("This is the article paragraph we want to keep intact."), merged)
    }

    @Test
    fun shouldMergeAccessibilityBlocks_requiresNearbyAlignedBodyBlocks() {
        assertTrue(
            shouldMergeAccessibilityBlocks(
                previous = block(text = "First line without ending punctuation", top = 0, left = 10, bottom = 20),
                next = block(text = "continues here", top = 24, left = 12, bottom = 44)
            )
        )

        assertFalse(
            shouldMergeAccessibilityBlocks(
                previous = block(text = "Far away line", top = 0, left = 10, bottom = 20),
                next = block(text = "other column", top = 24, left = 180, bottom = 44)
            )
        )
    }

    @Test
    fun mergeAccessibilityBlocks_trimsPeripheralUiNoiseAroundBody() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "Open in app", top = 0, left = 10, bottom = 12, isClickable = true),
                block(text = "A Good Article Title", top = 22, left = 14, bottom = 42, isHeading = true),
                block(text = "This is the first real body paragraph with enough content to count as substantial reading text.", top = 60, left = 14, bottom = 100),
                block(text = "This is the second real body paragraph, again long enough to count as the main content.", top = 110, left = 14, bottom = 150),
                block(text = "Share", top = 162, left = 14, bottom = 174, isClickable = true)
            )
        )

        assertEquals(
            listOf(
                "A Good Article Title",
                "This is the first real body paragraph with enough content to count as substantial reading text.",
                "This is the second real body paragraph, again long enough to count as the main content."
            ),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_filtersSocialCommentAndCaptionChrome() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    text = "This is the first real article paragraph with enough detail to count as the main reading body.",
                    top = 40,
                    left = 16,
                    bottom = 84,
                    right = 430
                ),
                block(text = "Like (19)", top = 94, left = 18, bottom = 112, right = 96, isClickable = true),
                block(text = "19 Likes", top = 118, left = 18, bottom = 136, right = 100, isClickable = true),
                block(text = "4 Restacks", top = 142, left = 18, bottom = 160, right = 116, isClickable = true),
                block(text = "View comments (4)", top = 166, left = 18, bottom = 184, right = 180, isClickable = true),
                block(text = "Photo by Jane Doe / Getty Images", top = 190, left = 18, bottom = 208, right = 260),
                block(text = "Post preview for Too Much Information", top = 214, left = 18, bottom = 232, right = 290),
                block(
                    text = "This is the second real article paragraph and it should remain after nearby social controls are removed.",
                    top = 250,
                    left = 16,
                    bottom = 294,
                    right = 430
                )
            )
        )

        val joined = merged.joinToString("\n")
        assertTrue(joined.contains("first real article paragraph"))
        assertTrue(joined.contains("second real article paragraph"))
        assertFalse(joined.contains("Like"))
        assertFalse(joined.contains("Restacks"))
        assertFalse(joined.contains("View comments"))
        assertFalse(joined.contains("Getty Images"))
        assertFalse(joined.contains("Post preview"))
    }

    @Test
    fun mergeAccessibilityBlocks_filtersMisalignedInlineNoise() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    text = "This is the first real paragraph with enough detail to count as substantial article text.",
                    top = 40,
                    left = 16,
                    bottom = 80,
                    right = 340
                ),
                block(
                    text = "Related",
                    top = 88,
                    left = 220,
                    bottom = 104,
                    right = 288
                ),
                block(
                    text = "This is the second real paragraph, again long enough and aligned with the article body.",
                    top = 112,
                    left = 16,
                    bottom = 152,
                    right = 344
                )
            )
        )

        assertEquals(
            listOf(
                "This is the first real paragraph with enough detail to count as substantial article text.",
                "This is the second real paragraph, again long enough and aligned with the article body."
            ),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_preserves_short_clickable_linked_name_inside_sentence() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "A table of contents is,", top = 40, left = 16, bottom = 62, right = 210),
                block(text = "John Doyle", top = 42, left = 214, bottom = 62, right = 304, isClickable = true),
                block(
                    text = "has been a close friend and mentor of mine for over two decades.",
                    top = 64,
                    left = 16,
                    bottom = 92,
                    right = 360
                )
            )
        )

        assertEquals(
            listOf("A table of contents is, John Doyle has been a close friend and mentor of mine for over two decades."),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_preserves_single_word_inline_link() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "A table of contents is", top = 40, left = 16, bottom = 62, right = 180),
                block(text = "here", top = 42, left = 184, bottom = 62, right = 220, isClickable = true)
            )
        )

        assertEquals(listOf("A table of contents is here"), merged)
    }

    @Test
    fun mergeAccessibilityBlocks_reorders_same_line_linked_name_before_body_fragment() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    text = "has been a close friend and mentor of mine for over two decades.",
                    top = 42,
                    left = 112,
                    bottom = 64,
                    right = 360
                ),
                block(text = "John Doyle,", top = 44, left = 16, bottom = 64, right = 102, isClickable = true)
            )
        )

        assertEquals(
            listOf("John Doyle, has been a close friend and mentor of mine for over two decades."),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_orders_same_line_inline_fragments_by_left_despite_top_jitter() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    text = "This is a live blog of Lecture 10 of my graduate seminar. A table of contents is",
                    top = 40,
                    left = 16,
                    bottom = 82,
                    right = 360
                ),
                block(
                    text = ", has been a close friend and mentor of mine for over two decades.",
                    top = 88,
                    left = 236,
                    bottom = 114,
                    right = 420
                ),
                block(
                    text = "John Doyle,",
                    top = 92,
                    left = 16,
                    bottom = 114,
                    right = 108
                ),
                block(
                    text = "he of robust control infamy",
                    top = 90,
                    left = 112,
                    bottom = 114,
                    right = 232,
                    isClickable = true
                ),
                block(
                    text = "here.",
                    top = 44,
                    left = 364,
                    bottom = 66,
                    right = 404,
                    isClickable = true
                )
            )
        )

        assertEquals(
            listOf(
                "This is a live blog of Lecture 10 of my graduate seminar. A table of contents is here.",
                "John Doyle, he of robust control infamy, has been a close friend and mentor of mine for over two decades."
            ),
            merged
        )
    }

    @Test
    fun mergeAccessibilityBlocks_handles_real_chrome_full_width_continuation_after_inline_phrase() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    text = "John Doyle, ",
                    top = 1830,
                    left = 46,
                    bottom = 1891,
                    right = 310
                ),
                block(
                    text = "he of robust control infamy",
                    top = 1830,
                    left = 307,
                    bottom = 1891,
                    right = 891,
                    isClickable = true
                ),
                block(
                    text = ", has been a close friend and mentor of mine for over two decades. And for the entirety of those two decades, he’s been yelling about the need for a unified theory of engineering architecture.",
                    top = 1830,
                    left = 46,
                    bottom = 2410,
                    right = 1026
                )
            )
        )

        assertEquals(
            listOf(
                "John Doyle, he of robust control infamy, has been a close friend and mentor of mine for over two decades. And for the entirety of those two decades, he’s been yelling about the need for a unified theory of engineering architecture."
            ),
            merged
        )
    }

    @Test
    fun trimBrowserFallbackBlocks_trims_leading_chrome_and_trailing_discussion() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Walk the Marble Malls - by Ben Recht - arg min",
                ": we build a simulator at some abstraction level, and then shape a policy by designing an appropriate set of costs and constraints.",
                "Walk the Marble Malls",
                "Identifying the elements of a theory of engineering architecture.",
                "APR 20, 2026",
                "John Doyle has been yelling about the need for a unified theory of engineering architecture for over two decades.",
                "Discussion about this post",
                "Comment by Nico Formanek"
            )
        )

        assertEquals(
            listOf(
                "Walk the Marble Malls",
                "Identifying the elements of a theory of engineering architecture.",
                "APR 20, 2026",
                "John Doyle has been yelling about the need for a unified theory of engineering architecture for over two decades."
            ),
            trimmed
        )
    }

    @Test
    fun trimBrowserFallbackBlocks_skipsEarlyNytChromeAndStopsBeforeFooterRepeats() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Trump Fires Board Members of Group That Oversees U.S. Science Funding - The New York Times SKIP TO SITE INDEX New York Times homepage Trump Administration",
                "Trump Fires Board Members of Group That Oversees U.S. Science Funding",
                "The dismissals from an independent board that oversees the National Science Foundation marked the president's latest assault on scientific research organizations.",
                "Social Media Share buttons, Save button, and Comments Panel with current comment count",
                "media",
                "Site Index",
                "Site Information Navigation",
                "The Trump administration on Friday dismissed members of an independent board that oversees the National Science Foundation, which finances much of the public scientific research in the United States.",
                "On Friday afternoon, National Science Board members received a terse email on behalf of President Donald J. Trump that said their position was terminated, effective immediately.",
                "See more on: Donald Trump T Brand Studio NYTCo Credit...",
                "Contact Us National Science Foundation Adam Sella © 2026 The New York Times Company Site Map Subscriptions Canada SKIP ADVERTISEMENT",
                "Social Media Share buttons, Save button, and Comments Panel with current comment count",
                "The Trump administration on Friday dismissed members of an independent board that oversees the National Science Foundation, which finances much of the public scientific research in the United States."
            )
        )

        val joined = trimmed.joinToString("\n")
        assertEquals(
            listOf(
                "Trump Fires Board Members of Group That Oversees U.S. Science Funding",
                "The dismissals from an independent board that oversees the National Science Foundation marked the president's latest assault on scientific research organizations.",
                "The Trump administration on Friday dismissed members of an independent board that oversees the National Science Foundation, which finances much of the public scientific research in the United States.",
                "On Friday afternoon, National Science Board members received a terse email on behalf of President Donald J. Trump that said their position was terminated, effective immediately."
            ),
            trimmed
        )
        assertFalse(joined.contains("Social Media Share buttons"))
        assertFalse(joined.contains("Site Index"))
        assertFalse(joined.contains("See more on"))
        assertFalse(joined.contains("Contact Us"))
    }

    @Test
    fun trimBrowserFallbackBlocks_skipsMidArticleWidgetsWithoutTruncatingBody() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "A Useful Article About Research Funding",
                "The opening dek summarizes the dispute and gives the reader enough context before the story begins.",
                "APR 27, 2026",
                "The first article paragraph explains the central dispute with enough sentence-like detail to count as real body text.",
                "Social Media Share buttons, Save button, and Comments Panel with current comment count",
                "Listen Â· 3:12 min",
                "View comments (8)",
                "Post preview for Another Article",
                "The second article paragraph should remain because these widgets appeared between article sections, not at the end.",
                "The third article paragraph gives one more concrete detail so the continuation cannot be mistaken for a short caption.",
                "Contact Us Site Map Subscriptions Canada SKIP ADVERTISEMENT",
                "This footer-adjacent duplicate paragraph should not survive once the true footer has started."
            )
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("first article paragraph"))
        assertTrue(joined.contains("second article paragraph should remain"))
        assertTrue(joined.contains("third article paragraph gives one more concrete detail"))
        assertFalse(joined.contains("Social Media Share buttons"))
        assertFalse(joined.contains("Listen"))
        assertFalse(joined.contains("View comments"))
        assertFalse(joined.contains("Post preview"))
        assertFalse(joined.contains("footer-adjacent duplicate"))
    }

    // Mirrors the DOM-cleanup rescue: one long closing paragraph after a
    // rescuable footer-token cluster must survive the trim.
    @Test
    fun trimBrowserFallbackBlocks_rescuesLoneFinalParagraphAfterMidArticleFooterCluster() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "A Useful Article About Research Funding",
                "The first article paragraph explains the central dispute with enough sentence-like detail to count as real body text.",
                "Contact Us Site Map Subscriptions Canada SKIP ADVERTISEMENT",
                "The lone closing paragraph resolves the dispute and records what the agency agreed to change, which is exactly the kind of ending a reader would miss if it were dropped."
            )
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("first article paragraph"))
        assertTrue(joined.contains("lone closing paragraph resolves the dispute"))
        assertFalse(joined.contains("Contact Us"))
    }

    @Test
    fun trimBrowserFallbackBlocks_skipsSubstackAuthorAndRecommendationChrome() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Your Attempt To Solve Debate Will Fail",
                "As a blogger, I hear about lots of projects to solve debate or disagree better, and I usually turn them down.",
                "Arguments rarely hinge on one person being simply wrong and stupid, because people usually weigh evidence differently.",
                "By Scott Alexander P(A|B) = [P(A)*P(B|A)]/P(B), all the rest is commentary.",
                "Nicholas Decker's avatar Misha Belkin's avatar Tabs The Dilbert Afterlife Still Alive Top Latest Substack Scott Alexander",
                "Ready for more?",
                "works that way, it does not really work that way. Suppose you are having an argument about COVID lockdowns.",
                "arguing on the Internet? No. Look closer. People like taking drive-by potshots on the Internet."
            ),
            sourceLabel = "https://www.astralcodexten.com/p/your-attempt-to-solve-debate-will"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("As a blogger"))
        assertTrue(joined.contains("Arguments rarely hinge"))
        assertTrue(joined.contains("works that way"))
        assertTrue(joined.contains("drive-by potshots"))
        assertFalse(joined.contains("all the rest is commentary"))
        assertFalse(joined.contains("avatar"))
        assertFalse(joined.contains("Ready for more"))
        assertFalse(joined.contains("Tabs"))
    }

    @Test
    fun trimBrowserFallbackBlocks_stripsWsjChromeWithoutRepeatingBody() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "White House Opposes Anthropic's Plan to Expand Access to Mythos Model",
                "Relationship is still complicated despite efforts from both sides to de-escalate",
                "Dario Amodei, Anthropic CEO and co-founder, speaking at the World Economic Forum in January 2026.",
                "Asia Dow, Author page for Robert McMillan Robert McMillan",
                "ARTIFICIAL INTELLIGENCE Skip to... falling Nikkei, Author page for Amrith Ramkumar Amrith Ramkumar Hang Seng, Shanghai, BSE Sensex, rising Singapore, Kospi,",
                "Anthropic Chief Executive Dario Amodei DENIS BALIBOUSE/REUTERS",
                "Quick Summary View more",
                "The White House opposes a plan from Anthropic to expand access to its powerful artificial-intelligence model Mythos, complicating the rollout of an AI tool capable of carrying out cyberattacks and sowing widespread disruptions online.",
                "This summary was generated with AI and reviewed by an editor.",
                "about how we use artificial intelligence in our journalism.",
                "Anthropic recently proposed letting roughly 70 additional companies and organizations use Mythos, which would have brought the total number of entities with access to about 120, people familiar with the matter said. Administration officials told the company they oppose the move because of concerns about security, the people said. Some White House officials also worried that Anthropic wouldn't have access to enough Utility Bar computing power to serve that many more entities without hampering the government's ability to use it effectively, one of the people said.",
                "The White House is involved in the rollout of Mythos because of the national-security risks posed by the model. Its ability to find and exploit software vulnerabilities has rattled government agencies and companies in recent weeks. The discussions between Anthropic and the White House are meant to address the risks and have served as an Utility Bar attempt to repair the relationship.",
                "Anthropic recently proposed letting roughly 70 additional companies and organizations use Mythos, which would have brought the total number of entities with access to about 120, people familiar with the matter said. Administration officials told the company they oppose the move because of concerns about security, the people said. Some White House officials also worried that Anthropic wouldn't have access to enough computing power to serve that many more entities without hampering the government's ability to use it effectively, one of the people said.",
                "The move by the White House to rebuff the request of Anthropic to let more organizations use Mythos shows that their relationship is still complicated despite efforts from both sides to ease tensions.",
                "The Global AI Race Coverage of advancements in artificial intelligence, selected by the editors GET WSJ'S AI NEWSLETTER",
                "Google Clears Pentagon to Use AI Tools in Classified Settings",
                "Market Data Powered by Celtra Copyright 2026 Dow Jones & Company, Inc. All Rights Reserved. 87990cbe856818d5eddac44c7b1cdeb8",
                "The move by the White House to rebuff the request of Anthropic to let more organizations use Mythos shows that their relationship is still complicated despite efforts from both sides to ease tensions."
            ),
            sourceLabel = "https://www.wsj.com/tech/ai/white-house-opposes-anthropics-plan-to-expand-access-to-mythos-model-dc281ab5"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("White House Opposes Anthropic"))
        assertTrue(joined.contains("The White House opposes a plan from Anthropic"))
        assertTrue(joined.contains("wouldn't have access to enough computing power"))
        assertTrue(joined.contains("served as an attempt to repair the relationship"))
        assertTrue(joined.contains("relationship is still complicated"))
        assertFalse(joined.contains("Utility Bar"))
        assertFalse(joined.contains("Quick Summary"))
        assertFalse(joined.contains("ARTIFICIAL INTELLIGENCE Skip"))
        assertFalse(joined.contains("DENIS BALIBOUSE"))
        assertFalse(joined.contains("The Global AI Race"))
        assertFalse(joined.contains("Google Clears Pentagon"))
        assertFalse(joined.contains("Market Data Powered"))
        assertEquals(1, trimmed.count { it.contains("Anthropic recently proposed") })
        assertEquals(1, trimmed.count { it.contains("relationship is still complicated") })
    }

    @Test
    fun trimBrowserFallbackBlocks_returnsEmptyWhenOnlyChromeSurvives() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Share",
                "Ready for more?",
                "Nicholas Decker's avatar Misha Belkin's avatar Tabs Top Latest Substack",
                "Contact Us Site Map Subscriptions"
            )
        )

        assertTrue(trimmed.isEmpty())
    }

    @Test
    fun joinAccessibilityBlockText_keepsDashWrappedContinuationTight() {
        assertEquals(
            "alpha\u2014beta",
            joinAccessibilityBlockText("alpha\u2014", "beta")
        )
    }

    @Test
    fun trimBrowserFallbackBlocks_economistStopsAtBlackBoxMarker() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Markets turn cautious as investors wait for another signal",
                "The move left analysts debating whether the shift would persist beyond the next quarter.",
                "APR 26, 2026",
                "This is the first real Economist paragraph collected from browser accessibility text.",
                "This is the second real Economist paragraph before the site-specific terminal marker.",
                "\u25A0",
                "This paragraph appears after the black rectangle and should not be included.",
                "More from The Economist"
            ),
            sourceLabel = "https://www.economist.com/finance-and-economics/example-article"
        )

        val joined = trimmed.joinToString("\n").lowercase()

        assertTrue(joined.contains("first real economist paragraph"))
        assertTrue(joined.contains("second real economist paragraph"))
        assertFalse(joined.contains("after the black rectangle"))
        assertFalse(joined.contains("more from the economist"))
    }
    @Test
    fun browserFallbackCapture_endToEnd_preserves_john_doyle_and_inline_linked_descriptor() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(text = "Walk the Marble Malls", top = 8, left = 16, bottom = 28, right = 240, isHeading = true),
                block(
                    text = "This is a live blog of Lecture 10 of my graduate seminar “Feedback, Learning, and Adaptation.” A table of contents is ",
                    top = 1537,
                    left = 46,
                    bottom = 1756,
                    right = 1029
                ),
                block(
                    text = "here",
                    top = 1695,
                    left = 506,
                    bottom = 1756,
                    right = 598,
                    isClickable = true
                ),
                block(
                    text = ".",
                    top = 1695,
                    left = 595,
                    bottom = 1756,
                    right = 612
                ),
                block(
                    text = "John Doyle, ",
                    top = 1830,
                    left = 46,
                    bottom = 1891,
                    right = 310
                ),
                block(
                    text = "he of robust control infamy",
                    top = 1830,
                    left = 307,
                    bottom = 1891,
                    right = 891,
                    isClickable = true
                ),
                block(
                    text = ", has been a close friend and mentor of mine for over two decades. And for the entirety of those two decades, he’s been yelling about the need for a unified theory of engineering architecture.",
                    top = 1830,
                    left = 46,
                    bottom = 2410,
                    right = 1026
                )
            )
        )

        val capture = requireNotNull(
            normalizeBrowserOpenFallbackCapture(
                text = merged.joinToString("\n\n"),
                title = "Walk the Marble Malls",
                sourceLabel = "https://www.argmin.net/p/walk-the-marble-malls",
                url = "https://www.argmin.net/p/walk-the-marble-malls"
            )
        )
        val parsed = parseCapturedTextReaderContent(
            rawText = capture.text,
            providedTitle = capture.title,
            fallbackTitle = "Captured text"
        )

        assertEquals("Walk the Marble Malls", parsed.title)
        assertEquals(
            listOf(
                "This is a live blog of Lecture 10 of my graduate seminar “Feedback, Learning, and Adaptation.” A table of contents is here.",
                "John Doyle, he of robust control infamy, has been a close friend and mentor of mine for over two decades. And for the entirety of those two decades, he’s been yelling about the need for a unified theory of engineering architecture."
            ),
            parsed.blocks.map { it.text }
        )
    }

    @Test
    fun trimBrowserFallbackBlocks_cleansNytCaptureAndCollapsesScrollOverlap() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "The Reckoning at the Justice Department",
                "President Biden at the White House on Tuesday. Doug Mills/The New York Times",
                "Supported by",
                "The investigation began quietly in March, SKIP ADVERTISEMENT with subpoenas issued to three former officials and a review of years of internal correspondence.",
                "Comments",
                "Our Coverage of the Justice Department",
                "Prosecutors spent months reviewing financial records and interviewing witnesses across three states, building what one official described as",
                "Prosecutors spent months reviewing financial records and interviewing witnesses across three states, building what one official described as the most complete picture yet of the scheme.",
                "Share full article",
                "The findings are expected to reach the attorney general before the end of the month, the people said.",
                "A version of this article appears in print on Section A, Page 1 of the New York edition with the headline: The Reckoning.",
                "Editors' Picks",
                "36 Hours in Lisbon: A Perfect Weekend Itinerary"
            ),
            sourceLabel = "https://www.nytimes.com/2026/07/05/us/politics/example.html"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("The Reckoning at the Justice Department"))
        assertTrue(joined.contains("began quietly in March, with subpoenas"))
        assertTrue(joined.contains("most complete picture yet of the scheme"))
        assertTrue(joined.contains("expected to reach the attorney general"))
        assertFalse(joined.contains("SKIP ADVERTISEMENT"))
        assertFalse(joined.contains("Doug Mills"))
        assertFalse(joined.contains("Supported by"))
        assertFalse(joined.contains("Share full article"))
        assertFalse(joined.contains("appears in print"))
        assertFalse(joined.contains("Editors' Picks"))
        assertFalse(joined.contains("Lisbon"))
        assertFalse(trimmed.any { it == "Comments" })
        assertFalse(joined.contains("Our Coverage of the Justice Department"))
        assertEquals(1, trimmed.count { it.contains("Prosecutors spent months") })
    }

    @Test
    fun isThinBrowserCapture_flagsFirstScreenOnlyCaptures() {
        val firstScreenBlocks = listOf(
            "At Trump's Direction, Federal Agencies Are Abandoning Discrimination Cases",
            "Kristian Thacker for The New York Times",
            "President Trump has tried to scale back anti-discrimination regulations that date back decades. Federal agencies have heeded his call.",
            "When Kenni Miller started as a shift manager in his local Sheetz convenience store in Altoona, Pa., he felt something that he rarely had as a Black man in the workplace."
        )
        val fullBlocks = (1..14).map { index ->
            "Paragraph $index of the article continues the reporting with additional interviews, documents and context gathered over several weeks of work."
        }

        assertTrue(
            isThinBrowserCapture(
                browserUrl = "https://nytimes.com/2026/07/05/us/politics/example.html",
                blocks = firstScreenBlocks,
                capturedText = firstScreenBlocks.joinToString("\n\n")
            )
        )
        assertFalse(
            isThinBrowserCapture(
                browserUrl = "https://nytimes.com/2026/07/05/us/politics/example.html",
                blocks = fullBlocks,
                capturedText = fullBlocks.joinToString("\n\n")
            )
        )
        assertFalse(
            isThinBrowserCapture(
                browserUrl = null,
                blocks = firstScreenBlocks,
                capturedText = firstScreenBlocks.joinToString("\n\n")
            )
        )
    }

    @Test
    fun trimBrowserFallbackBlocks_keepsReadingPastMidArticleWsjNewsletterCard() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Regulators Circle the AI Chip Market",
                "The first section of the article lays out how export controls reshaped the market over the past two years, according to analysts and company filings.",
                "The Global AI Race Coverage of advancements in artificial intelligence, selected by the editors GET WSJ'S AI NEWSLETTER",
                "SHARE YOUR THOUGHTS How should regulators weigh innovation against security? Join the conversation below.",
                "The second section continues the reporting with interviews from three chip designers who described scrambling to redesign products for the new rules.",
                "A final section describes what the companies expect from the next round of restrictions, which officials said could arrive before the end of the year.",
                "The Global AI Race Coverage of advancements in artificial intelligence, selected by the editors GET WSJ'S AI NEWSLETTER",
                "What to Read Next",
                "Market Data Powered by Celtra Copyright 2026 Dow Jones & Company, Inc. All Rights Reserved."
            ),
            sourceLabel = "https://www.wsj.com/tech/ai/regulators-circle-chip-market"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("first section of the article"))
        assertTrue(joined.contains("second section continues the reporting"))
        assertTrue(joined.contains("final section describes what the companies expect"))
        assertFalse(joined.contains("GET WSJ'S AI NEWSLETTER"))
        assertFalse(joined.contains("SHARE YOUR THOUGHTS"))
        assertFalse(joined.contains("What to Read Next"))
        assertFalse(joined.contains("Market Data Powered"))
    }

    @Test
    fun trimBrowserFallbackBlocks_stopsAtEndCardDespiteRecirculationDecks() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Tech Giants Reach Settlement Over AI Training Data",
                "The reporting in this article lays out the sequence of decisions that led to the settlement over several months of negotiation, according to people familiar with the discussions who described the talks as unusually tense from the very beginning.",
                "A second paragraph continues the article with additional detail about the terms of the agreement and the reaction from both sides of the case, including statements from the lead attorneys and two of the smaller plaintiffs.",
                "The Global AI Race Coverage of advancements in artificial intelligence, selected by the editors GET WSJ'S AI NEWSLETTER",
                "What Comes Next for the Chip Makers",
                "A look at how the biggest manufacturers are responding to the new rules and what analysts expect from the next earnings cycle.",
                "Inside the Battle Over AI Talent",
                "Companies are paying record packages to recruit researchers, and the bidding war is reshaping career paths across the industry.",
                "Market Data Powered by Celtra Copyright 2026 Dow Jones & Company, Inc. All Rights Reserved."
            ),
            sourceLabel = "https://www.wsj.com/tech/ai/settlement-story"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("sequence of decisions that led to the settlement"))
        assertTrue(joined.contains("second paragraph continues the article"))
        assertFalse(joined.contains("GET WSJ'S AI NEWSLETTER"))
        assertFalse(joined.contains("What Comes Next for the Chip Makers"))
        assertFalse(joined.contains("bidding war is reshaping career paths"))
    }

    @Test
    fun looksLikeHeadlineShapedBlock_matchesCardHeadlinesNotProse() {
        assertTrue(looksLikeHeadlineShapedBlock("What Comes Next for the Chip Makers"))
        assertTrue(looksLikeHeadlineShapedBlock("Inside the Battle Over AI Talent"))
        assertFalse(looksLikeHeadlineShapedBlock("The settlement was announced on Tuesday afternoon."))
        assertFalse(looksLikeHeadlineShapedBlock("and as the negotiations continued through the weekend the terms shifted"))
    }

    @Test
    fun trimBrowserFallbackBlocks_stripsWsjScrollAdMarkers() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "Shares of the company fell four percent after the announcement was released to investors early on Friday morning.",
                "Advertisement - Scroll to Continue",
                "Analysts said the selloff reflected broader concerns about Advertisement - Scroll to Continue the durability of subscription revenue in the second half."
            ),
            sourceLabel = "https://www.wsj.com/business/media/example-story"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("fell four percent after the announcement"))
        assertTrue(joined.contains("broader concerns about the durability of subscription revenue"))
        assertFalse(joined.contains("Scroll to Continue"))
    }

    @Test
    fun repairSplitSentenceBlocks_rejoinsInlineLinkFragments() {
        val repaired = repairSplitSentenceAccessibilityBlocks(
            listOf(
                "Medicine has wrestled with this tension for as long as it has existed, and as",
                "Hippocrates himself wrote",
                "more than two thousand years ago, the art is long and life is short.",
                "The next paragraph stands alone and should not be merged with anything else."
            )
        )

        assertEquals(2, repaired.size)
        assertEquals(
            "Medicine has wrestled with this tension for as long as it has existed, and as " +
                "Hippocrates himself wrote " +
                "more than two thousand years ago, the art is long and life is short.",
            repaired[0]
        )
    }

    @Test
    fun mergeAccessibilityBlocks_preservesDomOrderDespiteInflatedLinkBounds() {
        val blocks = listOf(
            block(
                "Some studies show a decline",
                top = 100, left = 40, bottom = 140, right = 300,
                isClickable = true
            ),
            block(
                "in average self-reported sleep time, dropping by 13 minutes over 27 years, while other research finds an increase or no meaningful change at all.",
                top = 104, left = 310, bottom = 150, right = 700
            )
        )
        // The link's touch bounds start above its sentence line; a geometric sort
        // would move it out of position. DOM order keeps the sentence intact.
        val inflated = listOf(
            blocks[0].copy(top = 62, bottom = 166),
            blocks[1]
        )

        val merged = mergeAccessibilityBlocks(inflated, preserveSourceOrder = true)

        val joined = merged.joinToString("\n")
        assertTrue(joined.contains("Some studies show a decline in average self-reported sleep time"))
    }

    @Test
    fun mergeAccessibilityBlocks_keepsShortLinkedSpansBetweenSentenceFragments() {
        val merged = mergeAccessibilityBlocks(
            listOf(
                block(
                    "Researchers often point to hunter-gatherer groups such as",
                    top = 0, left = 40, bottom = 40, right = 700
                ),
                block(
                    "the Hadza",
                    top = 50, left = 40, bottom = 96, right = 180,
                    isClickable = true
                ),
                block(
                    "of Tanzania, who spend much of their lives outdoors in the company of others and are among the most studied hunter-gatherer communities on earth.",
                    top = 104, left = 40, bottom = 150, right = 700
                ),
                block(
                    "The following paragraph continues the article with an entirely separate thought that runs long enough to count as a substantial body block.",
                    top = 400, left = 40, bottom = 440, right = 700
                )
            )
        )

        val joined = merged.joinToString("\n")
        assertTrue(joined.contains("such as the Hadza of Tanzania"))
    }

    @Test
    fun repairSplitSentenceBlocks_rejoinsLongerProseLinkedSpans() {
        val repaired = repairSplitSentenceAccessibilityBlocks(
            listOf(
                "Researchers have documented the health effects of isolation for decades, and",
                "one of the most concerning studies of loneliness came from the Whitehall II study",
                "of British civil servants, which tracked thousands of workers over many years."
            )
        )

        assertEquals(1, repaired.size)
        assertTrue(repaired[0].contains("and one of the most concerning studies"))
        assertTrue(repaired[0].contains("Whitehall II study of British civil servants"))
    }

    @Test
    fun looksLikeProseLinkedSpan_acceptsSentenceTextRejectsHeadlines() {
        assertTrue(looksLikeProseLinkedSpan("one of the most concerning studies of loneliness"))
        assertTrue(looksLikeProseLinkedSpan("from the Whitehall II study"))
        assertFalse(looksLikeProseLinkedSpan("36 Hours in Lisbon: A Perfect Weekend Itinerary"))
        assertFalse(looksLikeProseLinkedSpan("Read More"))
        assertFalse(looksLikeProseLinkedSpan("Trump on U.S. 250th Birthday: 'Nobody Can Be Like Us'"))
    }

    @Test
    fun repairSplitSentenceBlocks_doesNotGlueKickersOntoHeadlines() {
        val repaired = repairSplitSentenceAccessibilityBlocks(
            listOf(
                "Federal Agencies Are Abandoning Discrimination Cases",
                "Politics",
                "The first paragraph begins with a capital letter and stays separate from the headline."
            )
        )

        assertEquals(3, repaired.size)
    }

    @Test
    fun looksLikeNoisyAccessibilityBlock_dropsImageAltTextBlocks() {
        val altText = block(
            "A wide view of the courtroom with several officials seated at the defense table before the hearing began.",
            top = 100, left = 0, bottom = 160,
            className = "android.widget.Image"
        )
        val sameTextAsParagraph = block(
            "A wide view of the courtroom with several officials seated at the defense table before the hearing began.",
            top = 100, left = 0, bottom = 160
        )

        assertTrue(looksLikeNoisyAccessibilityBlock(altText))
        assertFalse(looksLikeNoisyAccessibilityBlock(sameTextAsParagraph))
    }

    @Test
    fun trimBrowserFallbackBlocks_dropsCaptionBlocksBeforeStandaloneCredits() {
        val trimmed = trimBrowserFallbackBlocks(
            listOf(
                "The article begins with a substantial paragraph describing the policy shift and its immediate consequences for agencies.",
                "President Trump at the White House on Tuesday, shortly before the order was signed.",
                "Doug Mills/The New York Times",
                "“We are going to enforce the law evenly,” the president said during the signing ceremony at the White House.",
                "Kristian Thacker for The New York Times",
                "A closing paragraph explains how the agencies plan to implement the directive over the coming months."
            ),
            sourceLabel = "https://www.nytimes.com/2026/07/05/us/politics/example.html"
        )

        val joined = trimmed.joinToString("\n")
        assertTrue(joined.contains("article begins with a substantial paragraph"))
        assertTrue(joined.contains("enforce the law evenly"))
        assertTrue(joined.contains("closing paragraph explains"))
        assertFalse(joined.contains("shortly before the order was signed"))
        assertFalse(joined.contains("Doug Mills"))
        assertFalse(joined.contains("Kristian Thacker"))
    }

    @Test
    fun looksLikeNoisyAccessibilityBlock_keepsProseStartingWithLikeOrSave() {
        val likeProse = block(
            "Like most economists, she expected the tariffs to raise consumer prices.",
            top = 100, left = 0, bottom = 140
        )
        val saveProse = block(
            "Save for the tariff question, the talks went smoothly for both delegations.",
            top = 150, left = 0, bottom = 190
        )
        val likeLabel = block("Like", top = 200, left = 0, bottom = 220)
        val shortSignUp = block("Sign up for our newsletter", top = 230, left = 0, bottom = 250)
        val longSignUpProse = block(
            "Sign up sheets circulated through the union hall for three days during the strike.",
            top = 260, left = 0, bottom = 300
        )

        assertFalse(looksLikeNoisyAccessibilityBlock(likeProse))
        assertFalse(looksLikeNoisyAccessibilityBlock(saveProse))
        assertTrue(looksLikeNoisyAccessibilityBlock(likeLabel))
        assertTrue(looksLikeNoisyAccessibilityBlock(shortSignUp))
        assertFalse(looksLikeNoisyAccessibilityBlock(longSignUpProse))
    }

    private fun block(
        text: String,
        top: Int,
        left: Int,
        bottom: Int,
        right: Int = 200,
        isHeading: Boolean = false,
        isClickable: Boolean = false,
        className: String = "android.widget.TextView",
        packageName: String = "com.example.app"
    ): AccessibilityTextBlock {
        return AccessibilityTextBlock(
            text = text,
            top = top,
            left = left,
            bottom = bottom,
            right = right,
            isHeading = isHeading,
            isClickable = isClickable,
            className = className,
            packageName = packageName
        )
    }
}
