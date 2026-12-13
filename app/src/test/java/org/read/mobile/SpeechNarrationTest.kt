package org.read.mobile

import org.junit.Assert.*
import org.junit.Test

class SpeechNarrationTest {
    private fun p(text: String, quote: Boolean = false) = ReaderBlock(ReaderBlockType.Paragraph, text, isQuote = quote)
    private fun h(text: String) = ReaderBlock(ReaderBlockType.Heading, text)

    @Test fun pitchTracksFullQuotationsButNotTermsOrUnmatchedPunctuation() {
        val text = "An introduction. \u201cWe measured twice. We were sure.\u201d They call it \u201cproof\u201d."
        val segments = buildSpeechSegments(listOf(p(text), p("\"A separate quote.\""), p("\"An open question.")))
        assertEquals(listOf(false, true, true, false, true, false), segments.map { it.isQuote })
        assertEquals(listOf(1f, 0.98f, 0.98f, 1f, 0.98f, 1f), segments.map { it.narrationPitch(true) })
        assertTrue(segments.all { it.narrationPitch(false) == 1f })
    }

    @Test fun allChunksOfLongBlockQuotesUseTheSamePitchThenReturnToNormal() {
        val blocks = listOf(p("The author replied:"), p("very long passage ".repeat(60) + "here.", true),
            p("More words without quotation marks.", true), p("My own conclusion."))
        val segments = buildSpeechSegments(blocks, firstBlockIndex = 6)
        assertTrue(segments.count { it.blockIndex == 7 } > 1)
        assertEquals(setOf(7, 8), segments.filter { it.isQuote }.map { it.blockIndex }.toSet())
        assertEquals(1f, segments.last().narrationPitch(true))
    }

    @Test fun smartSkippingStopsAtProseAndRestartsAfterReferenceSections() {
        val blocks = listOf(h("Table of Contents"), p("Outline."), p("Results .... 7"),
            p("Here is the introduction before our first heading."), h("Outline"), p("Keep this."),
            h("IV. Bibliography"), p("An author. A book."), h("Appendix"), p("More findings."),
            h("Footnotes"), p("Additional note."), h("Results"), p("The end."))
        assertEquals(listOf(3, 4, 5, 8, 9, 12, 13), buildSpeechSegments(blocks).map { it.blockIndex })
        assertEquals(blocks.indices.toList(), buildSpeechSegments(blocks, smartSkipping = false)
            .map { it.blockIndex }.distinct())
    }

    @Test fun romanLettersInOrdinaryWordsDoNotHideSections() {
        val blocks = listOf(h("Civil References"), p("This is a real paragraph."),
            h("Mix Citations"), p("This is another one."), h("iv. References"), p("Not body text."))
        assertEquals(listOf(0, 1, 2, 3), buildSpeechSegments(blocks).map { it.blockIndex })
    }

    @Test fun addressesAreSilentButLinkedWordsAndSourceOffsetsSurvive() {
        val text = "The field report (https://example.org/f?p=14) confirms this. Read more."
        val link = ReaderLink(4, 16, "https://example.org/report")
        val blocks = listOf(p(text).copy(links = listOf(link)), p("www.example.org/help"),
            p("https://example.org/" + "path/".repeat(100) + " Final sentence."))
        val segments = buildSpeechSegments(blocks)
        assertEquals(listOf(0, 0, 2), segments.map { it.blockIndex })
        val plan = buildSpeechPlaybackPlan(segments.first().text)
        assertEquals("The field report confirms this.", plan.spokenText)
        assertEquals(text.indexOf("confirms"), plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("confirms")))
        assertEquals(text.indexOf("Read"), segments[1].startOffset)
        assertEquals("Final sentence.", segments.last().text)
        assertEquals(text, blocks.first().text)
        assertTrue(buildSpeechSegments(blocks, smartSkipping = false).first().text.contains("https://"))
    }

    @Test fun essentialWebsiteNamesSurviveWithoutCredentialsOrTracking() {
        val text = "Visit https://user:pass@example.org/long/path?r=secret for details."
        val segment = buildSpeechSegments(listOf(p(text))).single()
        val plan = buildSpeechPlaybackPlan(segment.text)
        assertEquals("Visit example.org for details.", plan.spokenText)
        assertEquals(text.indexOf("details"), plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("details")))
    }

    @Test fun switchingSkippingKeepsTheWordAndNeverCarriesAnOffsetToTheNextBlock() {
        val store = ReaderPlaybackStore
        val blocks = listOf(h("Contents"), p("Chapter one."), h("Chapter one"), p("Keep this position."))
        store.loadDocument("switch-skip", "Notes", blocks, smartSkipping = false)
        store.setCurrentBlockAndOffset(3, 5)
        store.refreshSpeechPlan(smartSkipping = true)
        assertEquals(3, store.currentBlockIndex())
        assertEquals("this position.", store.currentPlaybackText())
        store.refreshSpeechPlan(smartSkipping = false)
        assertEquals("this position.", store.currentPlaybackText())
        store.setCurrentBlockAndOffset(1, 9)
        store.refreshSpeechPlan(smartSkipping = true)
        assertEquals(2, store.currentBlockIndex())
        assertEquals("Chapter one.", store.currentPlaybackText())
    }
}
