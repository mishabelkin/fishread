package org.read.mobile

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

data class SpeechVoiceOption(
    val name: String,
    val label: String,
    val detail: String,
    val languageLabel: String
)

data class SpeechEngineOption(
    val packageName: String,
    val label: String
)

internal const val DEFAULT_READER_SPEED = 1.0f
internal const val MIN_READER_SPEED = 0.6f
internal const val MAX_READER_SPEED = 3.0f

internal fun normalizeReaderSpeed(speed: Float): Float =
    speed.coerceIn(MIN_READER_SPEED, MAX_READER_SPEED)

internal fun queryInstalledSpeechEngines(context: Context): List<SpeechEngineOption> {
    val packageManager = context.applicationContext.packageManager
    val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
    return runCatching {
        packageManager.queryIntentServices(intent, 0)
            .mapNotNull { resolveInfo ->
                val serviceInfo = resolveInfo.serviceInfo ?: return@mapNotNull null
                val packageName = serviceInfo.packageName?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                SpeechEngineOption(
                    packageName = packageName,
                    label = resolveInfo.loadLabel(packageManager).toString()
                        .takeIf { it.isNotBlank() }
                        ?: packageName
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
    }.getOrDefault(emptyList())
}

internal fun resolveSelectedSpeechEnginePackage(
    selectedPackage: String?,
    installedEngines: List<SpeechEngineOption>
): String? {
    val normalized = selectedPackage?.takeIf { it.isNotBlank() } ?: return null
    return normalized.takeIf { selected ->
        installedEngines.any { it.packageName == selected }
    }
}

class SpeechSettingsRepository(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("reader_speech_settings", Context.MODE_PRIVATE)

    fun selectedVoiceName(): String? =
        prefs.getString(KEY_SELECTED_VOICE_NAME, null)?.takeIf { it.isNotBlank() }

    // null = the system default TTS engine. A non-null package confines speech
    // to that engine for THIS app only — it never touches the system-wide
    // default engine setting.
    fun selectedEnginePackage(): String? =
        prefs.getString(KEY_SELECTED_ENGINE_PACKAGE, null)?.takeIf { it.isNotBlank() }

    fun saveSelectedEnginePackage(enginePackage: String?) {
        val editor = prefs.edit()
        if (enginePackage.isNullOrBlank()) {
            editor.remove(KEY_SELECTED_ENGINE_PACKAGE)
        } else {
            editor.putString(KEY_SELECTED_ENGINE_PACKAGE, enginePackage)
        }
        editor.commit()
    }

    fun quoteNarration(): Boolean = prefs.getBoolean(KEY_QUOTE_NARRATION, true)

    fun saveQuoteNarration(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUOTE_NARRATION, enabled).apply()
    }

    fun smartSkipping(): Boolean = prefs.getBoolean(KEY_SMART_SKIPPING, true)

    fun saveSmartSkipping(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_SKIPPING, enabled).apply()
    }

    fun smartRewind(): Boolean = prefs.getBoolean(KEY_SMART_REWIND, true)

    fun saveSmartRewind(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_REWIND, enabled).apply()
    }

    fun continueWithReadingList(): Boolean =
        prefs.getBoolean(KEY_CONTINUE_WITH_READING_LIST, true)

    fun saveContinueWithReadingList(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONTINUE_WITH_READING_LIST, enabled).apply()
    }

    fun pronunciationRules(): List<PronunciationRule> =
        pronunciationRulesFromJson(prefs.getString(KEY_PRONUNCIATION_RULES, null))

    // Also updates the in-memory rules used for speech, so a fix applies from
    // the next sentence on.
    fun savePronunciationRules(rules: List<PronunciationRule>) {
        prefs.edit().putString(KEY_PRONUNCIATION_RULES, pronunciationRulesToJson(rules)).apply()
        UserPronunciationRules.set(rules)
    }

    fun selectedSpeed(): Float =
        normalizeReaderSpeed(prefs.getFloat(KEY_SELECTED_SPEED, DEFAULT_READER_SPEED))

    fun saveSelectedVoiceName(voiceName: String?) {
        val editor = prefs.edit()
        if (voiceName.isNullOrBlank()) {
            editor.remove(KEY_SELECTED_VOICE_NAME)
        } else {
            editor.putString(KEY_SELECTED_VOICE_NAME, voiceName)
        }
        editor.commit()
    }

    fun saveSelectedSpeed(speed: Float) {
        prefs.edit().putFloat(KEY_SELECTED_SPEED, normalizeReaderSpeed(speed)).commit()
    }

    companion object {
        private const val KEY_SELECTED_VOICE_NAME = "selected_voice_name"
        private const val KEY_SELECTED_SPEED = "selected_speed"
        private const val KEY_SELECTED_ENGINE_PACKAGE = "selected_engine_package"
        private const val KEY_QUOTE_NARRATION = "quote_narration"
        private const val KEY_SMART_SKIPPING = "smart_skipping"
        private const val KEY_SMART_REWIND = "smart_rewind"
        private const val KEY_CONTINUE_WITH_READING_LIST = "continue_with_reading_list"
        private const val KEY_PRONUNCIATION_RULES = "pronunciation_rules"
    }
}

internal fun Voice.toSpeechVoiceOption(): SpeechVoiceOption {
    val localeLabel = locale?.displayName?.replaceFirstChar {
        if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
    }.orEmpty()
    val detailParts = buildList {
        if (localeLabel.isNotBlank()) add(localeLabel)
        if (quality > 0) add(when (quality) {
            Voice.QUALITY_VERY_HIGH -> "Very high quality"
            Voice.QUALITY_HIGH -> "High quality"
            Voice.QUALITY_NORMAL -> "Normal quality"
            Voice.QUALITY_LOW -> "Low quality"
            Voice.QUALITY_VERY_LOW -> "Very low quality"
            else -> ""
        }.takeIf { it.isNotBlank() }.orEmpty())
        if (latency > 0) add(when (latency) {
            Voice.LATENCY_VERY_LOW -> "Very low latency"
            Voice.LATENCY_LOW -> "Low latency"
            Voice.LATENCY_NORMAL -> "Normal latency"
            Voice.LATENCY_HIGH -> "High latency"
            Voice.LATENCY_VERY_HIGH -> "Very high latency"
            else -> ""
        }.takeIf { it.isNotBlank() }.orEmpty())
        if (isNetworkConnectionRequired) add("Requires network")
    }.filter { it.isNotBlank() }

    return SpeechVoiceOption(
        name = name,
        label = buildString {
            append(localeLabel.ifBlank { "Voice" })
            val normalizedName = distinctiveVoiceNameTail(name)
            if (normalizedName.isNotBlank() && !localeLabel.contains(normalizedName, ignoreCase = true)) {
                append(" \u2022 ")
                append(normalizedName.replace('_', ' '))
            }
        }.trim(),
        detail = detailParts.joinToString(" \u2022 "),
        languageLabel = localeLabel
    )
}

// Piper-style voice names end in a generic tier word ("alba-medium",
// "ryan-medium"); a label built from the last token alone would render every
// such voice identically. Keep the preceding speaker token in that case.
private val GENERIC_VOICE_NAME_TAILS = setOf("local", "network", "low", "medium", "high", "x_low")

internal fun distinctiveVoiceNameTail(voiceName: String): String {
    val raw = voiceName.substringAfterLast('/')
    val tail = raw.substringAfterLast('-')
    if (tail.lowercase(Locale.US) !in GENERIC_VOICE_NAME_TAILS) {
        return tail
    }
    val preceding = raw.removeSuffix("-$tail").substringAfterLast('-')
    return if (preceding.isNotBlank() && !preceding.equals(tail, ignoreCase = true)) {
        "$preceding $tail"
    } else {
        tail
    }
}
