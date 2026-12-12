package org.read.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechCompletionWatchdogTest {
    private val timers = mutableMapOf<Runnable, Long>()
    private val failures = mutableListOf<String>()
    private val guard = SpeechCompletionWatchdog(
        { task, delay -> timers[task] = delay }, { timers.remove(it) }, { failures += it })
    private fun expire() {
        val task = timers.keys.single()
        timers.remove(task)
        task.run()
    }

    @Test fun engineThatStartsButNeverFinishesTimesOutOnce() {
        guard.started("a", 45, 1f)
        guard.started("a", 45, 1f)
        expire()
        assertEquals(listOf("a"), failures)
        assertTrue(timers.isEmpty())
    }

    @Test fun slowVoiceGetsTimeAndOnlyForwardProgressExtendsTheDeadline() {
        guard.started("a", 300, 0.6f)
        assertTrue(timers.values.single() >= 60_000)
        guard.progress("a", 270)
        expire()
        assertTrue(failures.isEmpty())
        assertTrue(timers.values.single() < 30_000)
        guard.progress("a", 270)
        guard.progress("other", 300)
        expire()
        assertEquals(listOf("a"), failures)
    }

    @Test fun lateTimeoutCannotInterruptReplacementOrPausedSpeech() {
        guard.started("a", 12, 1f)
        val stale = timers.keys.single()
        guard.started("b", 10, 1f)
        stale.run()
        val paused = timers.keys.single()
        guard.clear()
        paused.run()
        assertTrue(failures.isEmpty())
        assertTrue(timers.isEmpty())
    }
}
