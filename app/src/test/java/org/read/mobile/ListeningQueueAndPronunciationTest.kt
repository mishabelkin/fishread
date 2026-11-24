package org.read.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ListeningQueueAndPronunciationTest {

    @After
    fun clearRules() {
        UserPronunciationRules.set(emptyList())
    }

    private fun entry(label: String, done: Boolean = false) =
        ReadingListEntry(label, "", DocumentKind.WEB, label, 0L, done)

    @Test
    fun nextCandidates_followListOrderSkippingDoneItemsAndWrapping() {
        val list = listOf(entry("a"), entry("b"), entry("c", done = true), entry("d"))

        assertEquals(listOf("d", "a"), nextReadingListCandidatesForHeuristics(list, "b").map { it.sourceLabel })
        assertEquals(listOf("a", "b", "d"), nextReadingListCandidatesForHeuristics(list, "not-in-list").map { it.sourceLabel })
        assertTrue(nextReadingListCandidatesForHeuristics(listOf(entry("a")), "a").isEmpty())
    }

    @Test
    fun wordRangeAtOffset_picksTheWholeWordIncludingInnerPunctuation() {
        val text = "Researchers tested GPT-4 and O'Neill's model."
        fun wordAt(offset: Int) = wordRangeAtOffset(text, offset)?.let { text.substring(it.first, it.last + 1) }

        assertEquals("GPT-4", wordAt(text.indexOf("PT-")))
        assertEquals("O'Neill's", wordAt(text.indexOf("Neill")))
        assertEquals("model", wordAt(text.indexOf("model") + 2))
        assertNull(wordRangeAtOffset("  ...  ", 3))
    }

    @Test
    fun userRules_replaceWholeWordsAndRespectCapitalisation() {
        UserPronunciationRules.set(
            listOf(
                PronunciationRule("US", "U S"),
                PronunciationRule("kubernetes", "kew ber NET eez"),
                PronunciationRule("GPT-4", "G P T four")
            )
        )

        val plan = buildSpeechPlaybackPlan("The US told us that Kubernetes runs GPT-4 but not GPT-40.")

        assertEquals(
            "The U S told us that kew ber NET eez runs G P T four but not GPT-40.",
            plan.spokenText
        )
    }

    @Test
    fun userRules_mapSpokenOffsetsBackIntoTheOriginalText() {
        UserPronunciationRules.set(listOf(PronunciationRule("GPT-4", "G P T four")))
        val original = "Use GPT-4 today."
        val plan = buildSpeechPlaybackPlan(original)

        val spokenTodayStart = plan.spokenText.indexOf("today")
        assertEquals(original.indexOf("today"), plan.mapSpokenOffsetToOriginal(spokenTodayStart))
    }

    @Test
    fun pronunciationRules_roundTripThroughJson() {
        val rules = listOf(PronunciationRule("GPT-4", "G P T four"), PronunciationRule("Nguyen", "win"))
        assertEquals(rules, pronunciationRulesFromJson(pronunciationRulesToJson(rules)))
        assertEquals(emptyList<PronunciationRule>(), pronunciationRulesFromJson("not json"))
    }
}
