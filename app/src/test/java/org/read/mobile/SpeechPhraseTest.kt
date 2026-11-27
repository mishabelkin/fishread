package org.read.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPhraseTest {
    @After fun resetRules() = UserPronunciationRules.set(emptyList())

    private fun segments(text: String) =
        buildSpeechSegments(listOf(ReaderBlock(ReaderBlockType.Paragraph, text)))

    private fun spoken(text: String) = segments(text).map { buildSpeechPlaybackPlan(it.text).spokenText }

    @Test fun middleInitialIsSpokenAsALetterWithoutBreakingTheNameOrHighlight() {
        val original = "Vladimir V. Putin spoke. John F. Kennedy listened."
        val segments = segments(original)
        assertEquals(listOf("Vladimir V. Putin spoke.", "John F. Kennedy listened."), segments.map { it.text })
        val plan = buildSpeechPlaybackPlan(segments.first().text)
        assertEquals("Vladimir vee Putin spoke.", plan.spokenText)
        assertEquals(original.indexOf("Putin"), plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("Putin")))
        assertEquals("John eff Kennedy listened.", buildSpeechPlaybackPlan(segments.last().text).spokenText)
    }

    @Test fun titlesAndNumberedReferencesAreExpandedButRealSentenceEndsRemain() {
        assertEquals(listOf("Senator Jones cited Figure 2.", "She left at 5 P M.", "We stayed."),
            spoken("Sen. Jones cited Fig. 2. She left at 5 p.m. We stayed."))
        assertEquals(listOf("They crowned George V.", "The ceremony ended."),
            spoken("They crowned George V. The ceremony ended."))
        assertEquals(listOf("No.", "That is incorrect."), spoken("No. That is incorrect."))
    }

    @Test fun wholePhraseOverridesComponentsEvenAcrossAnUnrecognizedPeriodAndNonbreakingSpace() {
        UserPronunciationRules.set(listOf(PronunciationRule("vladimir v. putin", "the full name"),
            PronunciationRule("putin", "single word"), PronunciationRule("proj. delta", "project delta")))
        assertEquals(listOf("the full name visited project delta.", "Next item."),
            spoken("Vladimir V.\u00a0Putin visited Proj. Delta. Next item."))
    }

    @Test fun longSentenceChunkingDoesNotCutARecognizedPhrase() {
        UserPronunciationRules.set(listOf(PronunciationRule("proj. delta, phase two", "the project")))
        val original = "word ".repeat(58) + "Proj. Delta, phase two continues " + "today ".repeat(20) + "here."
        val parts = segments(original)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.text.length <= 300 && original.substring(it.startOffset, it.endOffset) == it.text })
        assertTrue(parts.any { buildSpeechPlaybackPlan(it.text).spokenText.contains("the project") })
    }

    @Test fun resumingAtTheInitialUsesFullNameContextButSpeaksOnlyTheSuffix() {
        val text = "Vladimir V. Putin spoke."
        val plan = buildSpeechPlaybackPlan(text, text.indexOf("V."))
        assertEquals("vee Putin spoke.", plan.spokenText)
        assertEquals(3, plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("Putin")))
    }

    @Test fun courtCasesDatesAndRegnalNumbersAreNotMiddleInitials() {
        assertEquals(listOf("Read Roe versus Wade on January 4.", "Not Chapter V.", "Background follows."),
            spoken("Read Roe v. Wade on Jan. 4. Not Chapter V. Background follows."))
        assertEquals(listOf("They crowned King George V.", "London celebrated."),
            spoken("They crowned King George V. London celebrated."))
    }

    @Test fun ruleEditReplansAlreadyOpenDocumentWithoutLosingListeningPosition() {
        val text = "We saw Proj. Delta. More news follows."
        ReaderPlaybackStore.loadDocument("phrase-replan", "News", listOf(ReaderBlock(ReaderBlockType.Paragraph, text)))
        assertEquals(3, ReaderPlaybackStore.segmentCount())
        ReaderPlaybackStore.setCurrentSegmentIndex(2)
        ReaderPlaybackStore.markRange(5, 9)
        UserPronunciationRules.set(listOf(PronunciationRule("proj. delta", "project delta")))
        ReaderPlaybackStore.refreshPronunciationBoundaries()
        assertEquals(2, ReaderPlaybackStore.segmentCount())
        assertEquals("news follows.", ReaderPlaybackStore.currentPlaybackText())
        assertEquals("We saw project delta.", buildSpeechPlaybackPlan(ReaderPlaybackStore.playbackTextForSegment(0)!!).spokenText)
    }
}
