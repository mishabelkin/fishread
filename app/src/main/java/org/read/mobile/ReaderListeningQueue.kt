package org.read.mobile

// Continuous listening through the "To read" list. The playback service owns
// the moment a document finishes, but only the app (ViewModel) can open
// documents, so the ViewModel registers a provider here while it is alive. If
// the app process has no ViewModel, playback simply stops at the end.
internal typealias NextDocumentProvider =
    suspend (finishedDocumentId: String, prepare: suspend (ReaderDocument) -> Unit) -> ReaderDocument?

internal object ReaderListeningQueue {
    @Volatile
    var nextDocumentProvider: NextDocumentProvider? = null
}

// Candidates in the order they appear on the "To read" screen: the unfinished
// items after the one just finished, then the ones before it. The finished
// document itself is never a candidate.
internal fun nextReadingListCandidatesForHeuristics(
    entries: List<ReadingListEntry>,
    finishedSourceLabel: String
): List<ReadingListEntry> {
    val unfinished = entries.filter { !it.isDone }
    val finishedIndex = entries.indexOfFirst { it.sourceLabel == finishedSourceLabel }
    if (finishedIndex < 0) {
        return unfinished.filterNot { it.sourceLabel == finishedSourceLabel }
    }
    val after = entries.drop(finishedIndex + 1).filter { !it.isDone }
    val before = entries.take(finishedIndex).filter { !it.isDone }
    return (after + before).filterNot { it.sourceLabel == finishedSourceLabel }
}

private val WORD_AT_OFFSET_REGEX =
    Regex("""[\p{L}\p{N}](?:[\p{L}\p{N}'’.\-]*[\p{L}\p{N}])?""")

// The word under a long-press: letters/digits joined by apostrophes, dots and
// hyphens ("GPT-4", "O'Neill", "U.S"). Returns null when the press was not on
// a word.
internal fun wordRangeAtOffset(text: String, offset: Int): IntRange? {
    if (text.isEmpty()) {
        return null
    }
    val clamped = offset.coerceIn(0, text.length - 1)
    DottedInitialisms.inProse.findAll(text).firstOrNull { clamped in it.range }?.let { return it.range }
    val word = WORD_AT_OFFSET_REGEX.findAll(text).firstOrNull { match ->
        clamped in match.range || clamped == match.range.last + 1
    } ?: return null
    return word.range
}
