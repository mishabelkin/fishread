package org.read.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPhraseTest {
    @After fun resetRules() = UserPronunciationRules.set(emptyList())

    private fun segments(text: String) =
        buildSpeechSegments(listOf(ReaderBlock(ReaderBlockType.Paragraph, text)))

    private fun spoken(text: String, smartSkipping: Boolean = true) =
        buildSpeechSegments(listOf(ReaderBlock(ReaderBlockType.Paragraph, text)), smartSkipping = smartSkipping)
            .map { buildSpeechPlaybackPlan(it.text).spokenText }

    @Test fun capturedInitialsHaveConsistentSpeechSelectionAndOffsets() {
        for (token in listOf("AI", "A.I", "A.I.", "A. I.", "A.\u00a0I.", "a. i.", "A.\u202fI.")) {
            val text = "Study $token today."
            assertEquals(listOf("Study ay eye today."), spoken(text))
            assertEquals("ay eye", pronunciationEditorDefault(token))
            for (offset in 6 until 6 + token.length) {
                assertEquals(6 until 6 + token.length, wordRangeAtOffset(text, offset))
                val plan = buildSpeechPlaybackPlan(text, offset)
                assertEquals("ay eye today.", plan.spokenText)
                assertEquals(text.indexOf("today") - offset, plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("today")))
            }
        }
        assertEquals(listOf("The United States uses eff bee eye reports."), spoken("The U. S. uses F. B. I. reports."))
        assertEquals(listOf("Use ay eye?", "Yes."), spoken("Use A. I.? Yes."))
        assertEquals(listOf("Plan A.", "I agree."), spoken("Plan A. I agree."))
        val visit = "Visit https://a.i/example and ai.org."
        assertEquals(listOf(visit), spoken(visit, smartSkipping = false))
        assertEquals(listOf("Visit a dot i and ai.org."), spoken(visit))
    }

    @Test fun oneUserRuleCoversDottedSpacedAndPlainAiInBodyAndSummary() {
        val line = "AI and A. I. support A.I. tools."
        val expected = "artificial intelligence and artificial intelligence support artificial intelligence tools."
        for (word in listOf("AI", "A.I.", "A. I.", "a.i")) {
            UserPronunciationRules.set(listOf(PronunciationRule(word, "artificial intelligence")))
            assertEquals(listOf(expected), spoken(line))
            assertEquals(expected, summarySpeechText(line))
        }
        assertEquals(listOf("Plan A.", "I agree."), spoken("Plan A. I agree."))
    }

    @Test fun dottedInitialsReachTheVoiceWithoutInternalStopsInAnyCase() {
        for (token in listOf("a.i.", "A.I.", "A.i.")) {
            val original = "We use $token daily. They study $token Next topic."
            assertEquals(listOf("We use ay eye daily.", "They study ay eye.", "Next topic."), spoken(original))
            val plan = buildSpeechPlaybackPlan(segments(original).first().text)
            assertEquals(original.indexOf("daily"), plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("daily")))
        }
        assertEquals(listOf("The eff bee eye briefed the United States team, for example, on fraud."),
            spoken("The f.b.i. briefed the U.S. team, e.g., on fraud."))
        assertEquals(listOf("Use ay eye?", "Yes."), spoken("Use A.I.? Yes."))
    }

    @Test fun longPressAndLegacyRulesCoverTheFinalDotButKeepSentenceEndings() {
        val original = "Study A.I. daily. We use a.i. Then stop."
        val start = original.indexOf("A.I.")
        for (offset in start until start + 4) {
            assertEquals(start until start + 4, wordRangeAtOffset(original, offset))
        }
        for (rule in listOf("a.i", "a.i.")) {
            UserPronunciationRules.set(listOf(PronunciationRule(rule, "artificial intelligence")))
            assertEquals(listOf("Study artificial intelligence daily.", "We use artificial intelligence.", "Then stop."), spoken(original))
            assertEquals("Try artificial intelligence today.", buildSpeechPlaybackPlan("Try a.i today.").spokenText)
        }
    }

    @Test fun dottedRulesDoNotMatchPartsOfDomainsOrLongerInitialisms() {
        UserPronunciationRules.set(listOf(PronunciationRule("a.i", "artificial intelligence")))
        val original = "Visit a.i.example or https://a.i/path for version 2.1."
        assertEquals(listOf(original), spoken(original, smartSkipping = false))
        assertEquals(listOf("Visit a.i.example or a dot i for version 2.1."), spoken(original))
        assertEquals(listOf("The ex ay eye team."), spoken("The x.a.i. team."))
    }

    @Test fun resumingInsideDottedInitialsNeverSendsAPartialTokenToTheVoice() {
        val original = "Read a.i. today."
        for (replacement in listOf("ay eye", "artificial intelligence")) {
            if (replacement != "ay eye") UserPronunciationRules.set(listOf(PronunciationRule("a.i", replacement)))
            val start = original.indexOf("a.i.")
            for (offset in start until start + 4) {
                val plan = buildSpeechPlaybackPlan(original, offset)
                assertEquals("$replacement today.", plan.spokenText)
                assertEquals(original.indexOf("today") - offset, plan.mapSpokenOffsetToOriginal(plan.spokenText.indexOf("today")))
            }
        }
    }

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

    @Test fun titlesNeedANameAndNumberedLabelsAreNotPeople() {
        for (sentence in listOf("She worked as a sales rep.", "It was next gen.", "He called his old prof.")) {
            assertEquals(listOf(sentence, "Then she quit."), spoken("$sentence Then she quit."))
        }
        assertEquals(listOf("Representative Lee met General Smith and Professor Jones."),
            spoken("Rep. Lee met Gen. Smith and Prof. Jones."))
        assertEquals(listOf("World War I.", "Germany invaded Belgium."), spoken("World War I. Germany invaded Belgium."))
        assertEquals(listOf("Try Plan B.", "Tomorrow is too late."), spoken("Try Plan B. Tomorrow is too late."))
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
        ReaderPlaybackStore.refreshSpeechPlan(smartSkipping = true)
        assertEquals(2, ReaderPlaybackStore.segmentCount())
        assertEquals("news follows.", ReaderPlaybackStore.currentPlaybackText())
        assertEquals("We saw project delta.", buildSpeechPlaybackPlan(ReaderPlaybackStore.segmentAt(0)!!.text).spokenText)
    }
}
