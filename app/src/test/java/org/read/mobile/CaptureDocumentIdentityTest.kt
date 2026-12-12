package org.read.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// OPEN uses android.net.Uri. A plain JVM test would exercise its exception
// fallback instead of Android's host, path, query and port handling.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CaptureDocumentIdentityTest {
    private fun canReopen(loaded: String, visible: String, speaking: Boolean = false) =
        shouldReusePlaybackForCapture(CaptureMode.OPEN,
            PlaybackUiState(currentDocumentId = loaded, hasSegments = true, isSpeaking = speaking), visible)

    @Test fun pausedReaderMatchesTheSameWebArticleOrPdfAcrossPageAnchors() {
        for (path in listOf("/Articles/Story", "/papers/sample.pdf")) {
            val url = "https://example.org$path"
            assertTrue(canReopen(url, "https://EXAMPLE.ORG$path#page=2"))
            assertFalse(canReopen(url, "$url/other"))
            assertTrue(canReopen(url, "$url/other", speaking = true))
        }
    }

    @Test fun pausedReaderDoesNotConfuseDifferentArticlesOrOrigins() {
        val source = "https://example.org:8443/News?article=A"
        assertTrue(canReopen(source, "$source#results"))
        for (other in listOf("https://example.org:8444/News?article=A", "https://example.org/News?article=A",
            "https://example.org:8443/news?article=A", "https://example.org:8443/News?article=a")) {
            assertFalse(other, canReopen(source, other))
        }
        assertTrue(canReopen("https://example.org:443/News", "https://example.org/News"))
    }
}
