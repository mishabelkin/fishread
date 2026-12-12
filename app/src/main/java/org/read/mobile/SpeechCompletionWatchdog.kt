package org.read.mobile

// Engines need not send word ranges. Allow enough time to read the whole
// remaining utterance, and extend that deadline only for measurable progress.
// All calls, including timer delivery, are on the playback service main thread.
internal class SpeechCompletionWatchdog(
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val onStalled: (String) -> Unit
) {
    private var active: String? = null
    private var lastEnd = 0
    private var timer: Runnable? = null

    fun started(id: String, length: Int, speed: Float) {
        if (id == active) return
        clear()
        active = id
        fun arm(observedEnd: Int) {
            val remaining = (length - observedEnd).coerceAtLeast(0)
            val delay = 8_000L + (remaining * 160.0 / normalizeReaderSpeed(speed)).toLong()
            val task = Runnable {
                if (active != id) return@Runnable
                if (lastEnd > observedEnd) arm(lastEnd) else {
                    clear()
                    onStalled(id)
                }
            }
            timer = task
            schedule(task, delay)
        }
        arm(0)
    }

    fun progress(id: String, end: Int) {
        if (id == active && end > lastEnd) lastEnd = end
    }

    fun clear() {
        timer?.let(remove)
        timer = null
        active = null
        lastEnd = 0
    }
}
