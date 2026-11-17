package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechVoiceRankingTest {

    private fun voice(
        name: String,
        language: String = "en",
        country: String = "US",
        quality: Int = 300,
        latency: Int = 300,
        requiresNetwork: Boolean = false
    ) = SpeechVoiceRankingInput(
        name = name,
        language = language,
        country = country,
        quality = quality,
        latency = latency,
        requiresNetwork = requiresNetwork
    )

    @Test
    fun comparator_ranksQualityWithinTheSameLocaleBucket() {
        val ranked = listOf(
            voice("en-us-legacy", quality = 300),
            voice("en-us-neural", quality = 500),
            voice("en-us-high", quality = 400)
        ).sortedWith(speechVoiceComparatorForHeuristics("en", "US"))

        assertEquals(
            listOf("en-us-neural", "en-us-high", "en-us-legacy"),
            ranked.map { it.name }
        )
    }

    @Test
    fun comparator_keepsDeviceLocaleAheadOfHigherQualityOtherLocales() {
        val ranked = listOf(
            voice("en-gb-neural", country = "GB", quality = 500),
            voice("en-us-normal", quality = 300),
            voice("fr-fr-neural", language = "fr", country = "FR", quality = 500)
        ).sortedWith(speechVoiceComparatorForHeuristics("en", "US"))

        assertEquals(
            listOf("en-us-normal", "en-gb-neural", "fr-fr-neural"),
            ranked.map { it.name }
        )
    }

    @Test
    fun comparator_breaksQualityTiesByLowerLatency() {
        val ranked = listOf(
            voice("en-us-slow", quality = 400, latency = 400),
            voice("en-us-fast", quality = 400, latency = 200)
        ).sortedWith(speechVoiceComparatorForHeuristics("en", "US"))

        assertEquals(listOf("en-us-fast", "en-us-slow"), ranked.map { it.name })
    }

    @Test
    fun pickBestQuality_choosesHighestQualityLocalDeviceLocaleVoice() {
        val best = pickBestQualityVoiceNameForHeuristics(
            voices = listOf(
                voice("en-us-legacy", quality = 300),
                voice("en-us-neural", quality = 500),
                voice("en-gb-neural", country = "GB", quality = 500)
            ),
            defaultLanguage = "en",
            defaultCountry = "US"
        )

        assertEquals("en-us-neural", best)
    }

    @Test
    fun pickBestQuality_neverPicksNetworkVoicesEvenWhenTheyRankHigher() {
        val best = pickBestQualityVoiceNameForHeuristics(
            voices = listOf(
                voice("en-us-network-neural", quality = 500, requiresNetwork = true),
                voice("en-us-local-high", quality = 400)
            ),
            defaultLanguage = "en",
            defaultCountry = "US"
        )

        assertEquals("en-us-local-high", best)
    }

    @Test
    fun pickBestQuality_fallsBackToEnglishOnNonEnglishDevices() {
        val best = pickBestQualityVoiceNameForHeuristics(
            voices = listOf(
                voice("en-us-neural", quality = 500),
                voice("ja-jp-neural", language = "ja", country = "JP", quality = 500)
            ),
            defaultLanguage = "de",
            defaultCountry = "DE"
        )

        assertEquals("en-us-neural", best)
    }

    @Test
    fun isRelevantSpeechVoice_keepsDeviceLanguageAndEnglishOnly() {
        assertTrue(
            isRelevantSpeechVoiceForHeuristics(voice("en-us"), "en", "US")
        )
        assertTrue(
            isRelevantSpeechVoiceForHeuristics(voice("en-gb", country = "GB"), "en", "US")
        )
        assertTrue(
            isRelevantSpeechVoiceForHeuristics(
                voice("de-voice", language = "de", country = "DE"),
                "de",
                "DE"
            )
        )
        assertFalse(
            isRelevantSpeechVoiceForHeuristics(
                voice("ja-voice", language = "ja", country = "JP"),
                "en",
                "US"
            )
        )
        // A voice whose model data is not downloaded cannot be offered even
        // when the language matches.
        assertFalse(
            isRelevantSpeechVoiceForHeuristics(
                voice("en-us-uninstalled").copy(requiresInstall = true),
                "en",
                "US"
            )
        )
    }

    @Test
    fun pickBestQuality_returnsNullWhenOnlyUnrelatedLanguagesExist() {
        val best = pickBestQualityVoiceNameForHeuristics(
            voices = listOf(
                voice("ja-jp-neural", language = "ja", country = "JP", quality = 500),
                voice("nameless", language = "", country = "", quality = 500)
            ),
            defaultLanguage = "en",
            defaultCountry = "US"
        )

        assertNull(best)
    }

    @Test
    fun resolveSelectedSpeechEnginePackage_keepsOnlyAnAdvertisedEngine() {
        val engines = listOf(
            SpeechEngineOption("com.example.fast", "Fast speech"),
            SpeechEngineOption("com.example.neural", "Neural speech")
        )

        assertEquals(
            "com.example.neural",
            resolveSelectedSpeechEnginePackage("com.example.neural", engines)
        )
        assertNull(resolveSelectedSpeechEnginePackage("com.example.removed", engines))
        assertNull(resolveSelectedSpeechEnginePackage(null, engines))
    }

    @Test
    fun distinctiveVoiceNameTail_preservesSpeakerForGenericQualityTiers() {
        assertEquals("alba medium", distinctiveVoiceNameTail("en_GB-alba-medium"))
        assertEquals("neural", distinctiveVoiceNameTail("en-us-neural"))
    }
}
