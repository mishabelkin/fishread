package org.read.mobile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PlaybackUiState(
    val currentDocumentId: String? = null,
    val documentRevision: String? = null,
    val playbackSession: Long = 0,
    val currentTitle: String = "Read!",
    val isReady: Boolean = false,
    val isSpeaking: Boolean = false,
    // The player intends to play (transport running). Differs from isSpeaking
    // while an utterance is starting, the engine is binding, or the next "To
    // read" item is loading; the UI must offer Pause in those states too.
    val isPlaying: Boolean = false,
    val waitingForSpeechEngine: Boolean = false,
    val hasSegments: Boolean = false,
    val speed: Float = 1.0f,
    val currentSegmentIndex: Int = 0,
    val currentCharOffset: Int = 0,
    val currentCharEnd: Int = 0,
    val currentBlockIndex: Int = -1,
    val currentSegmentRange: IntRange? = null,
    val manualNavigationVersion: Long = 0L,
    val statusMessage: String? = null
)

data class SpeechSegment(
    val text: String,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val sentenceStartOffset: Int = startOffset
)

private const val ESTIMATED_TTS_WORDS_PER_MINUTE_AT_1X = 170f

private val WORD_UNIT_REGEX = Regex("""\b[\p{L}\p{N}][\p{L}\p{N}'’\-]*\b""")
// One utterance per sentence wherever possible: splitting mid-sentence makes the
// engine apply end-of-phrase intonation and a pause at commas ("strange pauses").
// 300 chars covers nearly all news prose; only genuinely long sentences clause-split.
private const val MAX_SPEECH_SEGMENT_CHARS = 300

internal data class SpeechPlace(val blockIndex: Int, val charOffset: Int)

internal data class SpeechCheckpoint(val place: SpeechPlace, val pausedAtMs: Long? = null)

internal interface SpeechCheckpoints {
    fun readCheckpoint(): SpeechCheckpoint?
    fun read(): SpeechPlace? = readCheckpoint()?.place
    fun save(place: SpeechPlace, pausedAtMs: Long? = null)
}

object ReaderPlaybackStore {
    private val lock = Any()
    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private var segments: List<SpeechSegment> = emptyList()
    private var sourceBlocks = emptyList<ReaderBlock>()
    private var sourceFirstBlock = 0
    private var segmentRulesRevision = 0L
    private var cumulativeSegmentUnits: IntArray = intArrayOf(0)
    private var cumulativeSegmentWordUnits: IntArray = intArrayOf(0)
    private var totalSegmentUnits: Int = 0
    private var totalSegmentWordUnits: Int = 0
    private var checkpoints: SpeechCheckpoints? = null
    private var lastCheckpoint: SpeechPlace? = null
    private var pausedAtMs: Long? = null

    private fun checkpointLocked(state: PlaybackUiState, force: Boolean = false) {
        val store = checkpoints ?: return
        val segment = segments.getOrNull(state.currentSegmentIndex) ?: return
        val place = SpeechPlace(segment.blockIndex, segment.startOffset + state.currentCharOffset)
        if (force || place != lastCheckpoint) {
            store.save(place, pausedAtMs)
            lastCheckpoint = place
        }
    }

    private fun setUiStateLocked(transform: (PlaybackUiState) -> PlaybackUiState) {
        val previous = _uiState.value
        val next = withCurrentPlaybackVisualStateLocked(transform(previous))
        _uiState.value = next
        if (next.playbackSession == previous.playbackSession &&
            (next.currentSegmentIndex != previous.currentSegmentIndex ||
                next.manualNavigationVersion != previous.manualNavigationVersion || previous.isSpeaking && !next.isSpeaking)) {
            val clearPause = pausedAtMs != null && next.manualNavigationVersion != previous.manualNavigationVersion
            if (clearPause) pausedAtMs = null
            checkpointLocked(next, force = clearPause)
        }
    }

    private fun withCurrentPlaybackVisualStateLocked(state: PlaybackUiState): PlaybackUiState {
        val segment = segments.getOrNull(state.currentSegmentIndex)
        val blockIndex = segment?.blockIndex ?: -1
        val segmentRange = segment?.let {
            val safeStart = state.currentCharOffset.coerceIn(0, it.text.length)
            val safeEnd = state.currentCharEnd.coerceIn(safeStart, it.text.length)
            if (safeEnd > safeStart) {
                (it.startOffset + safeStart) until (it.startOffset + safeEnd)
            } else {
                (it.startOffset + safeStart).coerceAtMost(it.endOffset) until it.endOffset
            }
        }
        return if (
            state.currentBlockIndex == blockIndex &&
            state.currentSegmentRange == segmentRange
        ) {
            state
        } else {
            state.copy(
                currentBlockIndex = blockIndex,
                currentSegmentRange = segmentRange
            )
        }
    }

    fun loadDocument(document: ReaderDocument, repository: ReaderStorageRepository? = null) {
        // A headline-only capture still has something to read: the panel title.
        val first = document.opening.firstBodyIndex.coerceAtMost(document.displayBlocks.lastIndex.coerceAtLeast(0))
        loadDocument(document.sourceLabel, document.opening.headline ?: document.title,
            document.displayBlocks.subList(first, document.displayBlocks.size), first,
            repository?.speechCheckpoints(document.sourceLabel, document), document.revision)
    }

    internal fun loadDocument(documentId: String, title: String, blocks: List<ReaderBlock>, firstBlockIndex: Int = 0,
                              positions: SpeechCheckpoints? = null,
                              revision: String = textRevision(blocks, firstBlockIndex)) {
        synchronized(lock) {
            val current = _uiState.value
            if (current.currentDocumentId == documentId && current.documentRevision == revision && segments.isNotEmpty()) {
                return
            }

            if (current.isSpeaking) markPaused() else checkpointLocked(current)
            checkpoints = positions
            rebuildSpeechSegments(blocks, firstBlockIndex)
            val checkpoint = positions?.readCheckpoint()
            pausedAtMs = checkpoint?.pausedAtMs
            val saved = checkpoint?.place
            val index = saved?.let { indexForBlockAndOffset(it.blockIndex, it.charOffset) } ?: 0
            val segment = segments.getOrNull(index)
            val offset = if (saved != null && segment != null && saved.blockIndex == segment.blockIndex &&
                saved.charOffset in segment.startOffset until segment.endOffset)
                (saved.charOffset - segment.startOffset).coerceIn(0, (segment.text.length - 1).coerceAtLeast(0)) else 0
            // Merely opening an article should not create a listening checkpoint.
            lastCheckpoint = segment?.let { SpeechPlace(it.blockIndex, it.startOffset + offset) }
            setUiStateLocked {
                it.copy(
                    currentDocumentId = documentId,
                    documentRevision = revision,
                    playbackSession = current.playbackSession + 1,
                    currentTitle = title,
                    currentSegmentIndex = index,
                    currentCharOffset = offset,
                    currentCharEnd = offset,
                    manualNavigationVersion = 0L,
                    hasSegments = segments.isNotEmpty(),
                    isSpeaking = false,
                    statusMessage = null
                )
            }
        }
    }

    internal fun markPaused(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        if (segments.isEmpty() || pausedAtMs != null) return@synchronized
        pausedAtMs = nowMs
        checkpointLocked(_uiState.value, force = true)
    }

    // Consume the pause exactly once, when transport actually starts. Merely
    // opening the document, retrying TTS, or queuing another sentence never rewinds.
    internal fun resumeAfterPause(enabled: Boolean, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val paused = pausedAtMs ?: return@synchronized
        pausedAtMs = null
        val state = _uiState.value
        val current = segments.getOrNull(state.currentSegmentIndex) ?: return@synchronized
        val elapsed = nowMs - paused
        if (enabled && elapsed >= 5_000L) {
            val target = if (elapsed >= 2 * 60 * 60 * 1_000L) indexForBlock(current.blockIndex)
                else indexForBlockAndOffset(current.blockIndex, current.sentenceStartOffset)
            setUiStateLocked { it.copy(currentSegmentIndex = target, currentCharOffset = 0, currentCharEnd = 0) }
        }
        checkpointLocked(_uiState.value, force = true)
    }

    fun ensureSegments(blocks: List<ReaderBlock>) {
        synchronized(lock) {
            if (segments.isNotEmpty()) {
                return
            }
            rebuildSpeechSegments(blocks, 0)
            setUiStateLocked { it.copy(hasSegments = segments.isNotEmpty()) }
        }
    }

    private fun rebuildSpeechSegments(blocks: List<ReaderBlock>, firstBlock: Int) {
        sourceBlocks = blocks
        sourceFirstBlock = firstBlock
        segmentRulesRevision = UserPronunciationRules.revision
        segments = buildSpeechSegments(blocks, firstBlock)
        rebuildSegmentCaches()
    }

    // Replan at a queue flush, never under a queued engine callback. Re-anchor
    // by document position because edits can merge or split earlier sentences.
    internal fun refreshPronunciationBoundaries() = synchronized(lock) {
        if (segmentRulesRevision == UserPronunciationRules.revision) return@synchronized
        val state = _uiState.value
        val previous = segments.getOrNull(state.currentSegmentIndex) ?: return@synchronized
        val position = previous.startOffset + state.currentCharOffset
        rebuildSpeechSegments(sourceBlocks, sourceFirstBlock)
        val index = indexForBlockAndOffset(previous.blockIndex, position)
        val segment = segments.getOrNull(index) ?: return@synchronized
        val offset = (position - segment.startOffset).coerceIn(0, segment.text.length)
        setUiStateLocked { it.copy(currentSegmentIndex = index, currentCharOffset = offset, currentCharEnd = offset) }
    }

    fun clearStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun markReady(ready: Boolean) {
        _uiState.update { it.copy(isReady = ready) }
    }

    fun setSpeaking(speaking: Boolean) {
        synchronized(lock) { setUiStateLocked { it.copy(isSpeaking = speaking) } }
    }

    fun setPlaying(playing: Boolean) {
        _uiState.update { it.copy(isPlaying = playing) }
    }

    fun setWaitingForSpeechEngine(waiting: Boolean) {
        _uiState.update { it.copy(waitingForSpeechEngine = waiting) }
    }

    fun setStatus(message: String?) {
        _uiState.update { it.copy(statusMessage = message) }
    }

    fun setSpeed(speed: Float) {
        _uiState.update { it.copy(speed = speed) }
    }

    fun setCurrentSegmentIndex(index: Int) {
        synchronized(lock) {
            val clamped = when {
                segments.isEmpty() -> 0
                else -> index.coerceIn(0, segments.lastIndex)
            }
            setUiStateLocked {
                it.copy(
                    currentSegmentIndex = clamped,
                    currentCharOffset = 0,
                    currentCharEnd = 0,
                    manualNavigationVersion = it.manualNavigationVersion + 1
                )
            }
        }
    }

    fun setCurrentBlockAndOffset(blockIndex: Int, charOffset: Int) {
        synchronized(lock) {
            if (segments.isEmpty()) {
                setUiStateLocked {
                    it.copy(
                        currentSegmentIndex = 0,
                        currentCharOffset = 0,
                        currentCharEnd = 0,
                        manualNavigationVersion = it.manualNavigationVersion + 1
                    )
                }
                return
            }

            val clampedOffset = charOffset.coerceAtLeast(0)
            val exactIndex = segments.indexOfFirst { segment ->
                segment.blockIndex == blockIndex &&
                    clampedOffset >= segment.startOffset &&
                    clampedOffset < segment.endOffset
            }

            val selectedIndex = when {
                exactIndex >= 0 -> exactIndex
                else -> {
                    val blockSegments = segments.withIndex()
                        .filter { it.value.blockIndex == blockIndex }
                    when {
                        blockSegments.isEmpty() -> indexForBlock(blockIndex)
                        else -> blockSegments
                            .lastOrNull { clampedOffset >= it.value.startOffset }
                            ?.index
                            ?: blockSegments.first().index
                    }
                }
            }.coerceIn(0, segments.lastIndex)

            val selectedSegment = segments[selectedIndex]
            val maxOffset = (selectedSegment.text.length - 1).coerceAtLeast(0)
            val offsetWithinSegment = (clampedOffset - selectedSegment.startOffset)
                .coerceIn(0, maxOffset)

            setUiStateLocked {
                it.copy(
                    currentSegmentIndex = selectedIndex,
                    currentCharOffset = offsetWithinSegment,
                    currentCharEnd = offsetWithinSegment,
                    manualNavigationVersion = it.manualNavigationVersion + 1
                )
            }
        }
    }

    fun markRange(start: Int, end: Int) {
        synchronized(lock) {
            val currentState = _uiState.value
            val segment = segments.getOrNull(currentState.currentSegmentIndex) ?: return
            val clampedStart = start.coerceIn(0, segment.text.length)
            val clampedEnd = end.coerceIn(clampedStart, segment.text.length)
            if (
                currentState.currentCharOffset == clampedStart &&
                currentState.currentCharEnd == clampedEnd
            ) {
                return
            }
            setUiStateLocked {
                it.copy(
                    currentCharOffset = clampedStart,
                    currentCharEnd = clampedEnd
                )
            }
        }
    }

    fun currentPlaybackText(): String? {
        synchronized(lock) {
            val state = _uiState.value
            val segment = segments.getOrNull(state.currentSegmentIndex) ?: return null
            val offset = state.currentCharOffset.coerceIn(0, segment.text.length)
            return segment.text.substring(offset).takeIf { it.isNotBlank() }
        }
    }

    fun playbackTextForSegment(index: Int): String? {
        synchronized(lock) {
            return segments.getOrNull(index)?.text?.takeIf { it.isNotBlank() }
        }
    }

    fun indexForBlock(blockIndex: Int): Int {
        synchronized(lock) {
            return segments.indexOfFirst { it.blockIndex >= blockIndex }
                .takeIf { it >= 0 }
                ?: segments.lastIndex.coerceAtLeast(0)
        }
    }

    fun indexForBlockAndOffset(blockIndex: Int, charOffset: Int): Int {
        synchronized(lock) {
            val clampedOffset = charOffset.coerceAtLeast(0)
            val exactMatch = segments.indexOfFirst { segment ->
                segment.blockIndex == blockIndex &&
                    clampedOffset >= segment.startOffset &&
                    clampedOffset < segment.endOffset
            }
            if (exactMatch >= 0) {
                return exactMatch
            }

            val firstInBlock = segments.indexOfFirst { it.blockIndex == blockIndex }
            if (firstInBlock >= 0) {
                return firstInBlock
            }

            return segments.indexOfFirst { it.blockIndex >= blockIndex }
                .takeIf { it >= 0 }
                ?: segments.lastIndex.coerceAtLeast(0)
        }
    }

    fun segmentForBlockAndOffset(blockIndex: Int, charOffset: Int): SpeechSegment? {
        synchronized(lock) {
            val clampedOffset = charOffset.coerceAtLeast(0)
            return segments.firstOrNull { segment ->
                segment.blockIndex == blockIndex &&
                    clampedOffset >= segment.startOffset &&
                    clampedOffset < segment.endOffset
            } ?: segments.firstOrNull { it.blockIndex == blockIndex }
        }
    }

    fun currentSegment(): SpeechSegment? {
        synchronized(lock) {
            val state = _uiState.value
            return segments.getOrNull(state.currentSegmentIndex)
        }
    }

    fun currentSegmentText(): String? = currentSegment()?.text

    fun currentSegmentRange(): IntRange? = _uiState.value.currentSegmentRange

    fun currentPlaybackOffsetInBlock(): Int? {
        val segment = currentSegment() ?: return null
        val state = _uiState.value
        return (segment.startOffset + state.currentCharOffset).coerceIn(segment.startOffset, segment.endOffset)
    }

    fun currentBlockIndex(): Int = _uiState.value.currentBlockIndex

    fun advanceToNextSegment(): Boolean {
        synchronized(lock) {
            val nextIndex = _uiState.value.currentSegmentIndex + 1
            return if (nextIndex < segments.size) {
                setUiStateLocked { it.copy(currentSegmentIndex = nextIndex, currentCharOffset = 0, currentCharEnd = 0) }
                true
            } else {
                setUiStateLocked {
                    it.copy(
                        currentSegmentIndex = 0,
                        currentCharOffset = 0,
                        currentCharEnd = 0,
                        isSpeaking = false
                    )
                }
                false
            }
        }
    }

    fun hasSegments(): Boolean = synchronized(lock) { segments.isNotEmpty() }

    fun segmentCount(): Int = synchronized(lock) { segments.size }

    fun progressFraction(): Float {
        synchronized(lock) {
            if (segments.isEmpty() || totalSegmentUnits <= 0) {
                return 0f
            }

            val state = _uiState.value
            val currentIndex = state.currentSegmentIndex.coerceIn(0, segments.lastIndex)
            val currentSegment = segments[currentIndex]
            val consumedUnits = cumulativeSegmentUnits[currentIndex] +
                state.currentCharOffset.coerceIn(0, currentSegment.text.length)

            return (consumedUnits.toFloat() / totalSegmentUnits.toFloat()).coerceIn(0f, 1f)
        }
    }

    fun progressLabel(): String {
        synchronized(lock) {
            if (segments.isEmpty()) {
                return "0%"
            }
            val percent = (progressFraction() * 100f).toInt().coerceIn(0, 100)
            val remainingLabel = estimatedRemainingTimeLabel(_uiState.value)
            return if (remainingLabel == null) {
                "$percent%"
            } else {
                "$percent% \u00b7 $remainingLabel"
            }
        }
    }

    fun seekToProgressFraction(fraction: Float) {
        synchronized(lock) {
            if (segments.isEmpty()) {
                return
            }

            if (totalSegmentUnits <= 0) {
                setUiStateLocked { it.copy(currentSegmentIndex = 0, currentCharOffset = 0, currentCharEnd = 0) }
                return
            }

            val targetUnits = ((fraction.coerceIn(0f, 1f) * totalSegmentUnits).toInt())
                .coerceIn(0, (totalSegmentUnits - 1).coerceAtLeast(0))
            val targetIndex = findSegmentIndexForConsumedUnits(targetUnits)
            val targetSegment = segments[targetIndex]
            val offset = (targetUnits - cumulativeSegmentUnits[targetIndex])
                .coerceIn(0, targetSegment.text.length.coerceAtLeast(0))
            setUiStateLocked {
                it.copy(
                    currentSegmentIndex = targetIndex,
                    currentCharOffset = offset,
                    currentCharEnd = offset,
                    manualNavigationVersion = it.manualNavigationVersion + 1
                )
            }
        }
    }

    private fun segmentUnits(segment: SpeechSegment): Int = segment.text.length.coerceAtLeast(1)

    private fun estimatedRemainingTimeLabel(state: PlaybackUiState): String? {
        if (segments.isEmpty()) {
            return null
        }

        if (totalSegmentWordUnits <= 0) {
            return null
        }

        val currentIndex = state.currentSegmentIndex.coerceIn(0, segments.lastIndex)
        var consumedWordUnits = cumulativeSegmentWordUnits[currentIndex].toFloat()

        val currentSegment = segments[currentIndex]
        val currentSegmentUnits =
            cumulativeSegmentWordUnits[currentIndex + 1] - cumulativeSegmentWordUnits[currentIndex]
        if (currentSegmentUnits > 0) {
            val segmentProgressFraction = if (currentSegment.text.isEmpty()) {
                0f
            } else {
                state.currentCharOffset
                    .coerceIn(0, currentSegment.text.length)
                    .toFloat() / currentSegment.text.length.toFloat()
            }
            consumedWordUnits += currentSegmentUnits * segmentProgressFraction
        }

        val remainingWordUnits = (totalSegmentWordUnits.toFloat() - consumedWordUnits).coerceAtLeast(0f)
        val effectiveSpeed = state.speed.coerceAtLeast(0.1f)
        val remainingMinutes = remainingWordUnits / (ESTIMATED_TTS_WORDS_PER_MINUTE_AT_1X * effectiveSpeed)
        return formatRemainingReadingTime(remainingMinutes)
    }

    private fun segmentWordUnits(segment: SpeechSegment): Int {
        // Called for every segment on document load; the pattern must not be
        // recompiled per call (a long PDF yields 1000+ segments).
        return WORD_UNIT_REGEX
            .findAll(segment.text)
            .count()
            .coerceAtLeast(1)
    }

    private fun rebuildSegmentCaches() {
        val count = segments.size
        cumulativeSegmentUnits = IntArray(count + 1)
        cumulativeSegmentWordUnits = IntArray(count + 1)
        var textUnits = 0
        var wordUnits = 0
        segments.forEachIndexed { index, segment ->
            textUnits += segmentUnits(segment)
            wordUnits += segmentWordUnits(segment)
            cumulativeSegmentUnits[index + 1] = textUnits
            cumulativeSegmentWordUnits[index + 1] = wordUnits
        }
        totalSegmentUnits = textUnits
        totalSegmentWordUnits = wordUnits
    }

    private fun findSegmentIndexForConsumedUnits(targetUnits: Int): Int {
        var low = 0
        var high = segments.lastIndex
        while (low <= high) {
            val mid = (low + high).ushr(1)
            val start = cumulativeSegmentUnits[mid]
            val end = cumulativeSegmentUnits[mid + 1]
            when {
                targetUnits < start -> high = mid - 1
                targetUnits >= end -> low = mid + 1
                else -> return mid
            }
        }
        return segments.lastIndex.coerceAtLeast(0)
    }

    private fun formatRemainingReadingTime(minutes: Float): String {
        val totalSeconds = (minutes * 60f).toInt().coerceAtLeast(0)
        return when {
            totalSeconds < 45 -> "<1m left"
            totalSeconds < 3600 -> "${((totalSeconds + 30) / 60).coerceAtLeast(1)}m left"
            else -> {
                val hours = totalSeconds / 3600
                val minutesPart = ((totalSeconds % 3600) + 30) / 60
                if (minutesPart <= 0) {
                    "${hours}h left"
                } else {
                    "${hours}h ${minutesPart}m left"
                }
            }
        }
    }
}

fun buildSpeechSegments(blocks: List<ReaderBlock>, firstBlockIndex: Int = 0): List<SpeechSegment> {
    var skipBackMatter = false
    return buildList {
        blocks.forEachIndexed { relativeIndex, block ->
            val index = firstBlockIndex + relativeIndex
            when (block.type) {
                ReaderBlockType.Heading -> {
                    val heading = block.text.trim()
                    if (heading.isBlank()) {
                        return@forEachIndexed
                    }
                    if (isReferenceSectionHeading(heading)) {
                        skipBackMatter = true
                        return@forEachIndexed
                    }
                    if (skipBackMatter) {
                        return@forEachIndexed
                    }
                    add(
                        SpeechSegment(
                            text = if (heading.last() in ".!?") heading else "$heading.",
                            blockIndex = index,
                            startOffset = 0,
                            endOffset = heading.length
                        )
                    )
                }

                ReaderBlockType.Paragraph -> {
                    if (skipBackMatter) {
                        return@forEachIndexed
                    }
                    val text = block.text.trim()
                    if (text.isBlank()) {
                        return@forEachIndexed
                    }
                    splitParagraphForSpeech(text).forEach { slice ->
                        val cleaned = cleanSpeechTextForPlayback(slice.text)
                        if (cleaned.isNotBlank()) {
                            add(
                                SpeechSegment(
                                    text = cleaned,
                                    blockIndex = index,
                                    startOffset = slice.startOffset,
                                    endOffset = slice.endOffset,
                                    sentenceStartOffset = slice.sentenceStartOffset
                                )
                            )
                        }
                    }
                }

                ReaderBlockType.Metadata, ReaderBlockType.Footnote -> Unit
            }
        }
    }
}

private data class SpeechSlice(
    val text: String,
    val startOffset: Int,
    val endOffset: Int,
    val sentenceStartOffset: Int = startOffset
)

// A sentence ends at . ! ? (or an ellipsis) only when whitespace or the end of
// the text follows, optionally after closing quotes/brackets. "3.5", "$1.2",
// "example.com" and "v2.0" therefore stay inside one sentence.
private val SPEECH_SENTENCE_END_REGEX = Regex("""[.!?…]+["'”’)\]]*(?=\s|$)""")

private fun splitParagraphForSpeech(
    text: String,
    maxChunkLength: Int = MAX_SPEECH_SEGMENT_CHARS
): List<SpeechSlice> {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.isBlank()) {
        return emptyList()
    }

    // The protected copy has the same length as `normalized`, so match ranges map
    // directly back onto the original text.
    val protectedNormalized = speechBoundaryMask(normalized)
    val sentenceRanges = mutableListOf<IntRange>()
    var sentenceStart = 0
    SPEECH_SENTENCE_END_REGEX.findAll(protectedNormalized).forEach { match ->
        sentenceRanges += sentenceStart until match.range.last + 1
        sentenceStart = match.range.last + 1
    }
    if (sentenceStart < normalized.length) {
        sentenceRanges += sentenceStart until normalized.length
    }
    val sentences = sentenceRanges
        .mapNotNull { range ->
            val rawSlice = normalized.substring(range.first, range.last + 1)
            val sentenceText = rawSlice.trim()
            if (sentenceText.isBlank()) {
                null
            } else {
                val leadingTrim = rawSlice.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                val trailingTrimmedLength = rawSlice.trimEnd().length
                SpeechSlice(
                    text = sentenceText,
                    startOffset = range.first + leadingTrim,
                    endOffset = range.first + trailingTrimmedLength
                )
            }
        }

    if (sentences.isEmpty()) {
        return listOf(
            SpeechSlice(
                text = normalized,
                startOffset = 0,
                endOffset = normalized.length
            )
        )
    }

    return sentences.flatMap { sentence ->
        if (sentence.text.length > maxChunkLength) {
            splitSpeechSliceByLength(sentence,
                protectedNormalized.substring(sentence.startOffset, sentence.endOffset), maxChunkLength)
        } else {
            listOf(sentence)
        }
    }.ifEmpty {
        listOf(
            SpeechSlice(
                text = normalized,
                startOffset = 0,
                endOffset = normalized.length
            )
        )
    }
}


private fun splitSpeechSliceByLength(
    slice: SpeechSlice,
    boundaryMask: String,
    maxChunkLength: Int
): List<SpeechSlice> {
    if (slice.text.length <= maxChunkLength) {
        return listOf(slice)
    }

    val chunks = mutableListOf<SpeechSlice>()
    var index = 0
    while (index < slice.text.length) {
        while (index < slice.text.length && slice.text[index].isWhitespace()) {
            index++
        }
        if (index >= slice.text.length) {
            break
        }

        val hardEnd = (index + maxChunkLength).coerceAtMost(slice.text.length)
        val end = preferredSpeechChunkEnd(boundaryMask, index, hardEnd, maxChunkLength)
        val rawChunk = slice.text.substring(index, end)
        val trimmedChunk = rawChunk.trimEnd()
        if (trimmedChunk.isNotBlank()) {
            chunks += SpeechSlice(
                text = trimmedChunk,
                startOffset = slice.startOffset + index,
                endOffset = (slice.startOffset + index + trimmedChunk.length).coerceAtMost(slice.endOffset),
                sentenceStartOffset = slice.startOffset
            )
        }
        index = if (end > index) end else hardEnd
    }

    return chunks.ifEmpty { listOf(slice) }
}

private fun preferredSpeechChunkEnd(
    text: String,
    start: Int,
    hardEnd: Int,
    maxChunkLength: Int
): Int {
    if (hardEnd >= text.length) {
        return hardEnd
    }

    // Prefer a late clause boundary, then any unprotected word boundary. A
    // saved phrase shorter than the limit can thus move intact to the next chunk.
    val earliestClause = start + maxChunkLength * 3 / 5
    for (index in hardEnd - 1 downTo earliestClause) {
        if (text[index] in ",;:" && text[index + 1].isWhitespace()) return index + 1
    }
    for (index in hardEnd downTo start + 1) {
        if (text[index].isWhitespace()) return index
    }
    return hardEnd
}

// Keep the punctuation after a dotted initialism: "e.g.," and "A.I.?"
// contain an abbreviation dot followed by a separate grammatical mark.
private val REDUNDANT_SPEECH_PUNCTUATION = Regex("""([,;:!?]|(?<![a-zA-Z]\.[a-zA-Z])(?<![a-zA-Z]\. [a-zA-Z])\.)(?:\s*[,.;:!?])+""")

private fun cleanSpeechTextForPlayback(text: String): String {
    if (text.isBlank()) {
        return ""
    }

    var cleaned = text

    cleaned = FIXED_SUPERSCRIPT_CITATION_REGEX.replace(cleaned, "")
    cleaned = BRACKETED_CONTENT_REGEX.replace(cleaned) { match ->
        val content = match.groupValues.getOrNull(1).orEmpty()
        if (looksLikeBracketCitation(content)) " " else match.value
    }
    cleaned = PARENTHETICAL_NUMERIC_CITATION_REGEX.replace(cleaned, " ")
    cleaned = PARENTHETICAL_CONTENT_REGEX.replace(cleaned) { match ->
        val content = match.groupValues.getOrNull(1).orEmpty()
        if (looksLikeCitationParenthetical(content)) " " else match.value
    }

    cleaned = cleaned
        .replace(Regex("""\s+([,.;:!?])"""), "$1")
        .replace(REDUNDANT_SPEECH_PUNCTUATION, "$1")
        .replace(Regex("""\(\s*\)"""), "")
        .replace(Regex("""\[\s*]"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    return cleaned.takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
}

private fun isReferenceSectionHeading(text: String): Boolean {
    val normalized = text
        .lowercase()
        .replace(Regex("""^[0-9ivxlcdm.\-\s]+"""), "")
        .replace(Regex("""[^a-z\s]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    return normalized in setOf(
        "references",
        "reference list",
        "bibliography",
        "works cited",
        "citations",
        "references and notes",
        "notes and references",
        "literature cited"
    )
}

private fun looksLikeCitationParenthetical(content: String): Boolean {
    val normalized = content.replace(Regex("\\s+"), " ").trim()
    if (normalized.isBlank()) {
        return false
    }
    if (PARENTHETICAL_NUMERIC_ONLY_REGEX.matches(normalized)) {
        return true
    }
    if (!YEAR_REGEX.containsMatchIn(normalized)) {
        return false
    }

    val lower = normalized.lowercase()
    return lower.contains("et al") ||
        lower.startsWith("see ") ||
        lower.startsWith("cf ") ||
        lower.startsWith("cf. ") ||
        lower.startsWith("e.g. ") ||
        lower.startsWith("i.e. ") ||
        lower.startsWith("compare ") ||
        lower.startsWith("contra ") ||
        normalized.contains(';') ||
        AUTHOR_YEAR_CITATION_REGEX.containsMatchIn(normalized) ||
        YEAR_REGEX.findAll(normalized).count() >= 2
}

private val NUMERIC_CITATION_REGEX =
    Regex("""\[\s*\d+(?:\s*[-,;]\s*\d+|\s*(?:–|—)\s*\d+)*\s*]""")

private fun looksLikeBracketCitation(content: String): Boolean {
    val normalized = content.replace(Regex("\\s+"), " ").trim()
    if (normalized.isBlank()) {
        return false
    }
    return BRACKETED_REFERENCE_LIST_REGEX.matches(normalized)
}

private val BRACKETED_CONTENT_REGEX = Regex("""\[([^\[\]]*)]""")

private val PARENTHETICAL_CONTENT_REGEX = Regex("""\(([^()]*)\)""")

private val YEAR_REGEX = Regex("""\b(?:19|20)\d{2}[a-z]?\b""")

private val AUTHOR_YEAR_CITATION_REGEX =
    Regex("""\b[A-Z][A-Za-z'`\-]+(?:\s+(?:and|&)\s+[A-Z][A-Za-z'`\-]+)?(?:\s+et al\.?)?(?:,\s*|\s+)(?:19|20)\d{2}[a-z]?\b""")

private val PARENTHETICAL_NUMERIC_CITATION_REGEX =
    Regex("""\(\s*\d{1,3}(?:\s*[-,;\u2013\u2014]\s*\d{1,3})*\s*\)""")

private val PARENTHETICAL_NUMERIC_ONLY_REGEX =
    Regex("""\d{1,3}(?:\s*[-,;\u2013\u2014]\s*\d{1,3})*""")

private val BRACKETED_REFERENCE_LIST_REGEX =
    Regex("""(?:[\p{L}\d+]*\d[\p{L}\d+]*)(?:\s*[-,;\u2013\u2014]\s*(?:[\p{L}\d+]*\d[\p{L}\d+]*))*""")

private val FIXED_SUPERSCRIPT_CITATION_REGEX =
    Regex("""(?:(?<=\p{L})|(?<=[\]\)\.,;:!?]))[\u00B9\u00B2\u00B3\u2070\u2074-\u2079]+""")

private val SUPERSCRIPT_CITATION_REGEX =
    Regex("""(?:(?<=\p{L})|(?<=[\]\)\.,;:!?]))[¹²³⁴⁵⁶⁷⁸⁹⁰]+""")
