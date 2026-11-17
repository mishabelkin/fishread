package org.read.mobile

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

// Plain mirror of the Voice fields the ranking needs, so the ordering logic
// stays unit-testable without an Android runtime.
internal data class SpeechVoiceRankingInput(
    val name: String,
    val language: String,
    val country: String,
    val quality: Int,
    val latency: Int,
    val requiresNetwork: Boolean,
    val requiresInstall: Boolean = false
)

internal fun Voice.toSpeechVoiceRankingInput(): SpeechVoiceRankingInput {
    return SpeechVoiceRankingInput(
        name = name.orEmpty(),
        language = locale?.language.orEmpty(),
        country = locale?.country.orEmpty(),
        quality = quality,
        latency = latency,
        requiresNetwork = isNetworkConnectionRequired,
        requiresInstall = runCatching {
            features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
        }.getOrDefault(false)
    )
}

// Locale affinity buckets: exact device locale first, then same language, then
// English (captured articles are overwhelmingly English), then everything else.
internal fun speechVoiceLocaleBucketForHeuristics(
    voice: SpeechVoiceRankingInput,
    defaultLanguage: String,
    defaultCountry: String
): Int {
    val language = voice.language.lowercase(Locale.US)
    if (language.isBlank()) {
        return 4
    }
    val country = voice.country.uppercase(Locale.US)
    val deviceLanguage = defaultLanguage.lowercase(Locale.US)
    val deviceCountry = defaultCountry.uppercase(Locale.US)
    return when {
        language == deviceLanguage && country == deviceCountry -> 0
        language == deviceLanguage -> 1
        language == "en" -> 2
        else -> 3
    }
}

// Within a locale bucket the engine's reported quality rank decides (higher is
// better), then latency (lower is better), then name for a stable order.
internal fun speechVoiceComparatorForHeuristics(
    defaultLanguage: String,
    defaultCountry: String
): Comparator<SpeechVoiceRankingInput> {
    return compareBy<SpeechVoiceRankingInput> {
        speechVoiceLocaleBucketForHeuristics(it, defaultLanguage, defaultCountry)
    }
        .thenByDescending { it.quality }
        .thenBy { it.latency }
        .thenBy { it.name }
}

// The picker and the automatic default only deal in voices the user can
// actually listen to: device language or English. Multilingual engines
// (Kokoro ships 53 speakers across 8+ languages) otherwise flood the list
// with dozens of unusable entries.
internal fun isRelevantSpeechVoiceForHeuristics(
    voice: SpeechVoiceRankingInput,
    defaultLanguage: String,
    defaultCountry: String
): Boolean {
    // Voices whose model data is not on the device yet (engines flag them
    // with the notInstalled feature) cannot be listened to and must not be
    // offered.
    if (voice.requiresInstall) {
        return false
    }
    return speechVoiceLocaleBucketForHeuristics(voice, defaultLanguage, defaultCountry) <= 2
}

// The automatic choice when the user has not pinned a voice: the best-quality
// offline voice matching the device language (or English). Returns null when
// only unrelated-language voices exist — the engine default is a better bet
// than reading English articles with an unrelated-language voice.
internal fun pickBestQualityVoiceNameForHeuristics(
    voices: List<SpeechVoiceRankingInput>,
    defaultLanguage: String,
    defaultCountry: String
): String? {
    return voices
        .asSequence()
        .filterNot { it.requiresNetwork }
        .filter { it.name.isNotBlank() }
        .filter { isRelevantSpeechVoiceForHeuristics(it, defaultLanguage, defaultCountry) }
        .sortedWith(speechVoiceComparatorForHeuristics(defaultLanguage, defaultCountry))
        .firstOrNull()
        ?.name
}
