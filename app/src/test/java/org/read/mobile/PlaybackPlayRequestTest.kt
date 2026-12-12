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
