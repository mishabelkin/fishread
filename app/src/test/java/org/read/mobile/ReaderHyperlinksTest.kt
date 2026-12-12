package org.read.mobile

import android.app.Application
import android.graphics.Rect
import android.text.SpannableString
import android.text.Spanned
import android.text.style.URLSpan
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReaderHyperlinksTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val url = "https://example.org/research/notes"

    @Test fun htmlKeepsOnlyTheLinkedOccurrencesWithTheirOwnDestinations() {
        val html = """
            <html><head><title>Field notes</title></head><body>
            <article data-testid="post-content"><div class="body markup"><h1>Field notes</h1>
            <p>The record was compared with the first <a href="../one"><b>record</b><span> (opens new window)</span></a>
            and then against a separate <a href="/two">record<span>opens in a new tab</span></a><span>opens new window</span> from the other team.</p>
            <p>The software opens a new window when the observer submits the measurement, and keeps the original worksheet intact.</p>
            <p>The <a href="javascript:void(0)">unpublished measurements</a> were retained for comparison with future visits.</p>
            </div></article></body></html>
        """.trimIndent()
        assertHtmlLinks(html)
        assertHtmlLinks(html.replace("data-testid=\"post-content\"", "").replace("class=\"body markup\"", ""))
    }

    private fun assertHtmlLinks(html: String) {
        val blocks = ReaderDocumentLoader(app).loadFromHtml(html, url).blocks
        val first = blocks.single { "compared with" in it.text }
        assertEquals("The record was compared with the first record and then against a separate record from the other team.", first.text)
        val expected = listOf(first.text.indexOf("record", 11), first.text.lastIndexOf("record"))
        assertEquals(expected, first.links.map { it.start })
        assertEquals(listOf("record", "record"), first.links.map { first.text.substring(it.start, it.end) })
        assertEquals(listOf("https://example.org/one", "https://example.org/two"), first.links.map { it.url })
        assertTrue(blocks.any { "software opens a new window when" in it.text })
        assertTrue(blocks.single { "unpublished measurements" in it.text }.links.isEmpty())
    }

    @Test fun fishCapturePreservesTargetAndDropsAnnouncementsThroughIntentAndCache() {
        val root = node("", 0)
        val label = "independent field notes"
        val body = "The observers spent the winter comparing their measurements and kept a separate set of $label for the following spring."
        val parent = node(body.replace(label, "$label, opens new window"), 150)
        val child = node("$label, opens new window", 150, true)
        child.extras.putCharSequence("AccessibilityNodeInfo.targetUrl", url)
        shadowOf(parent).addChild(child)
        shadowOf(root).addChild(parent)
        shadowOf(root).addChild(node("opens new window", 300))
        val evidence = linkedSetOf<LinkEvidence>()
        val capture = ReadAccessibilityService().extractCapturedBlocks(root, false, true, evidence).joinToString("\n\n")
        assertEquals(body, capture)
        val spans = resolveReaderLinks(capture, evidence)
        assertEquals(listOf(ReaderLink(body.indexOf(label), body.indexOf(label) + label.length, url)), spans)

        val source = ReaderAccessibilityIntents.createCapturedTextSourceLabel("Field observations")
        val intent = ReaderAccessibilityIntents.createOpenCapturedTextIntent(app, capture, "Field observations", source, spans)
        val doc = ReaderDocumentLoader(app).loadFromPlainText(capture, "Field observations", source,
            ReaderAccessibilityIntents.readLinks(intent, capture))
        assertEquals(spans, doc.blocks.single().links)
        val repo = ReaderStorageRepository(app)
        repo.saveDocumentCache(doc)
        assertEquals(doc.blocks, repo.loadUsableCachedDocument(source)?.blocks)
        val fallback = BrowserOpenFallbackCapture(capture, "Field observations", url, spans)
        val backup = ReaderAccessibilityIntents.createOpenUrlIntent(app, url, fallback)
        assertEquals(spans, ReaderAccessibilityIntents.readLinks(backup, capture))
    }

    @Test fun paragraphCleanupMapsSpansAfterTitleRemovalAndWhitespaceFolding() {
        val raw = "Field notes\n\nFirst observations came from our two field teams, including the marked  research\nnotes , which remain available for comparison."
        val start = raw.indexOf("research")
        val end = raw.indexOf(" ,")
        val doc = ReaderDocumentLoader(app).loadFromPlainText(raw, "Field notes", url, listOf(
            ReaderLink(0, 11, "$url/title"), ReaderLink(start, end, url)
        ))
        val body = doc.blocks.single()
        val link = body.links.single()
        assertEquals(url, link.url)
        assertEquals("research notes", body.text.substring(link.start, link.end))
    }

    @Test fun linkInALaterWindowSurvivesAWidgetWithTheSameLabel() {
        val intro = "Despite the bitter cold, the team tracked the lake throughout the winter and published its first observations of the new season."
        val label = "measurements"
        val paragraph = "The scientists made their $label public and provided the raw data for the other teams to independently check their results."
        val ending = "The project concluded when the summer fieldwork was complete and the two groups met again to discuss their results."
        val widget = node("", 200).apply { viewIdResourceName = "com.android.chrome:id/quick_summary" }
        shadowOf(widget).addChild(node(label, 200, true).apply {
            extras.putCharSequence("AccessibilityNodeInfo.targetUrl", "$url/digest")
        })
        val parent = node(paragraph, 300)
        shadowOf(parent).addChild(node(label, 300, true).apply {
            extras.putCharSequence("AccessibilityNodeInfo.targetUrl", url)
        })
        val evidence = linkedSetOf<LinkEvidence>()
        val service = ReadAccessibilityService()
        fun snapshot(vararg children: AccessibilityNodeInfo): List<String> {
            val root = node("", 0)
            children.forEach { shadowOf(root).addChild(it) }
            return service.extractCapturedBlocks(root, false, true, evidence)
        }
        val early = snapshot(node(intro, 100), node(ending, 500))
        val late = snapshot(node(intro, 100), widget, parent, node(ending, 500))
        val raw = trimBrowserFallbackBlocks(mergeBrowserSnapshots(early, late), url).joinToString("\n\n")
        val doc = ReaderDocumentLoader(app).loadFromPlainText(raw, "Field notes", url, resolveReaderLinks(raw, evidence))
        assertEquals(listOf(intro, paragraph, ending), doc.bodyBlocks.map { it.text })
        val span = doc.bodyBlocks[1].links.single()
        assertEquals(label, paragraph.substring(span.start, span.end))
        assertEquals(url, span.url)
    }

    @Test fun nativeSpansAndAmbiguousCaptureLabelsDoNotInventLinks() {
        val text = SpannableString("One source differs from the other source.")
        val at = text.toString().lastIndexOf("source")
        text.setSpan(URLSpan(url), at, at + 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        assertEquals(listOf(ReaderLink(at, at + 6, url)), resolveReaderLinks(text.toString(), spannedLinkEvidence(text)))
        assertTrue(resolveReaderLinks(text.toString(), listOf(LinkEvidence("source", url))).isEmpty())
        assertTrue(resolveReaderLinks("source", listOf(LinkEvidence("source", url), LinkEvidence("source", "$url/other"))).isEmpty())
        assertTrue(resolveReaderLinks("Read the sourcebook.", listOf(LinkEvidence("source", url))).isEmpty())
        assertEquals("Field observations", resolveAccessibilityNodeTextCandidate(null, "Field observations, opens new window", true)?.text)
    }

    private fun node(value: String, top: Int, clickable: Boolean = false): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain().apply {
            text = value
            packageName = "com.android.chrome"
            className = "android.widget.TextView"
            isVisibleToUser = true
            isClickable = clickable
            setBoundsInScreen(Rect(20, top, 950, top + 80))
        }
}
