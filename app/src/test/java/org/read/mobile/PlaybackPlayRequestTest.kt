package org.read.mobile

import android.content.Intent
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.media3.common.Player
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackPlayRequestTest {
    private fun withService(run: (ReaderPlaybackService) -> Unit) {
        ShadowTextToSpeech.addLanguageAvailability(Locale.getDefault())
        ReaderPlaybackStore.loadDocument("play-request-test", "Article",
            listOf(ReaderBlock(ReaderBlockType.Paragraph, "This is a readable article.")))
        val controller = Robolectric.buildService(ReaderPlaybackService::class.java).create()
        try { run(controller.get()) } finally { controller.destroy() }
    }

    private fun ReaderPlaybackService.command(action: String) {
        onStartCommand(Intent("org.read.mobile.action.$action").setClass(this, ReaderPlaybackService::class.java), 0, 1)
    }
    private fun engine() = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())

    @Implements(TextToSpeech::class)
    class RecordingVoice : ShadowTextToSpeech() {
        val pitches = mutableListOf<Float>()
        val pauses = mutableListOf<Pair<Int, Long>>()

        @Implementation
        protected fun playSilentUtterance(duration: Long, mode: Int, id: String): Int {
            assertEquals(TextToSpeech.QUEUE_ADD, mode)
            assertTrue(id.startsWith("pause_"))
            pauses.add(spokenTextList.size to duration)
            return TextToSpeech.SUCCESS
        }

        @Implementation
        protected fun setPitch(pitch: Float): Int {
            pitches.add(pitch)
            return TextToSpeech.SUCCESS
        }
    }

    @Test
    @Config(shadows = [RecordingVoice::class])
    fun quoteCuePrecedesOnlyThePassageAndTheNarratorPitchIsRestored() = withService { service ->
        val voice = engine() as RecordingVoice
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        ReaderPlaybackStore.loadDocument("pitch-test", "Field notes", listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "The author writes."),
            ReaderBlock(ReaderBlockType.Paragraph, "This is the original passage.", isQuote = true),
            ReaderBlock(ReaderBlockType.Paragraph, "My response follows.")))
        // Trigger the same queue fill used by play without waiting for Media3's audio clock.
        ReflectionHelpers.callInstanceMethod<Void>(service, "playCurrentSegment")
        assertEquals(listOf("The author writes.", "Quote", "This is the original passage.", "My response follows."),
            voice.spokenTextList.toList())
        assertEquals(listOf(2 to 150L), voice.pauses)
        assertEquals(listOf(1f, 1f, 0.98f, 1f), voice.pitches)
        assertEquals(3, ReaderPlaybackStore.segmentCount())
        assertEquals(0, ReaderPlaybackStore.currentBlockIndex())
    }

    @Test
    @Config(shadows = [RecordingVoice::class])
    fun startingOnAQuoteCuesOnlyOnceAcrossSentencesAndParagraphs() = withService { service ->
        val voice = engine() as RecordingVoice
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        ReaderPlaybackStore.loadDocument("long-quote", "Article", listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "First line. Second line.", isQuote = true),
            ReaderBlock(ReaderBlockType.Paragraph, "Another paragraph.", isQuote = true)))
        ReflectionHelpers.callInstanceMethod<Void>(service, "playCurrentSegment")
        assertEquals(listOf("Quote", "First line.", "Second line.", "Another paragraph."), voice.spokenTextList.toList())
        assertEquals(listOf(1 to 150L), voice.pauses)
        assertEquals(listOf(1f, 0.98f, 0.98f, 0.98f), voice.pitches)
    }

    @Test
    @Config(shadows = [RecordingVoice::class])
    fun midQuoteResumeDoesNotRepeatTheCue() = withService { service ->
        val voice = engine() as RecordingVoice
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        ReaderPlaybackStore.loadDocument("resume-quote", "Article", listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "Already reading here.", isQuote = true)))
        ReaderPlaybackStore.markRange(8, 15)
        ReflectionHelpers.callInstanceMethod<Void>(service, "playCurrentSegment")
        assertEquals(listOf("reading here."), voice.spokenTextList.toList())
        assertTrue(voice.pauses.isEmpty())
        assertEquals(listOf(0.98f), voice.pitches)
    }

    @Test
    @Config(shadows = [RecordingVoice::class])
    fun disablingQuoteNarrationRemovesCuePauseAndPitchChange() = withService { service ->
        val voice = engine() as RecordingVoice
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        SpeechSettingsRepository(service).saveQuoteNarration(false)
        ReaderPlaybackStore.loadDocument("plain-quote", "Article", listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "Original words.", isQuote = true)))
        ReflectionHelpers.callInstanceMethod<Void>(service, "playCurrentSegment")
        assertEquals(listOf("Original words."), voice.spokenTextList.toList())
        assertTrue(voice.pauses.isEmpty())
        assertEquals(listOf(1f), voice.pitches)
    }

    @Test fun aRevisionReplacesActiveSpeechButDoesNotRestartPausedSpeech() = withService { service ->
        val voice = engine()
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        fun revise(text: String) {
            ReaderPlaybackStore.loadDocument("play-request-test", "Article",
                listOf(ReaderBlock(ReaderBlockType.Paragraph, text)))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            ReaderPlaybackStore.setPlaying(true)
            ReflectionHelpers.callInstanceMethod<Void>(service, "playCurrentSegment")
            revise("Here is the corrected paragraph.")
            assertEquals("Here is the corrected paragraph.", voice.lastSpokenText)
            ReaderPlaybackStore.setPlaying(false)
            revise("Do not start this until requested.")
            assertEquals("Here is the corrected paragraph.", voice.lastSpokenText)
        } finally {
            ReaderPlaybackStore.setPlaying(false)
        }
    }

    @Test fun mediaSessionUsesTheSameCancellableStartupAsTheReader() = withService { service ->
        val media = ReflectionHelpers.getField<Player>(service, "sessionPlayer")
        media.play()
        assertTrue(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        media.playWhenReady = false
        assertFalse(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        engine().onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(media.playWhenReady)
        assertNull(engine().lastSpokenText)
    }

    @Test fun playThenPauseBeforeVoiceIsReadyDoesNotStartLater() = withService { service ->
        service.command("PLAY")
        assertTrue(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        service.command("PAUSE")
        assertFalse(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        val voice = engine()
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ReaderPlaybackStore.uiState.value.isReady)
        assertFalse(ReaderPlaybackStore.uiState.value.isPlaying)
        assertNull(voice.lastSpokenText)
    }

    @Test fun failedBindMakesPlayAvailableAndOldEngineCannotClaimTheRetry() = withService { service ->
        service.command("PLAY")
        val old = engine()
        old.onInitListener.onInit(TextToSpeech.ERROR)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        assertFalse(ReaderPlaybackStore.uiState.value.statusMessage.isNullOrBlank())
        service.command("PLAY")
        assertNotSame(old, engine())
        old.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ReaderPlaybackStore.uiState.value.waitingForSpeechEngine)
        assertFalse(ReaderPlaybackStore.uiState.value.isReady)
    }
}
