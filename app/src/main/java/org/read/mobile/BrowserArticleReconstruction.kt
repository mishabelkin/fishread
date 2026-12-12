package org.read.mobile

/**
 * A browser accessibility tree is a snapshot, not an append-only stream. A later
 * traversal can fill a gap above the current viewport or regroup several nodes.
 * Keep the original strings (including punctuation and link labels) as the source
 * of truth. Only an unambiguous shared block can place text inside an old window.
 */
internal fun mergeBrowserSnapshots(previous: List<String>, snapshot: List<String>): List<String> {
    val incoming = removeAdjacentOverlaps(snapshot)
    if (previous.isEmpty()) return incoming
    if (incoming.isEmpty() || previous == incoming) return previous

    val positions = HashMap<String, Int>()
    previous.forEachIndexed { i, text -> positions[text] = if (text in positions) -1 else i }
    val counts = incoming.groupingBy { it }.eachCount()
    val result = ArrayList<String>(previous.size)
    var oldStart = 0
    var newStart = 0
    fun addGap(oldEnd: Int, newEnd: Int) {
        val old = previous.subList(oldStart, oldEnd)
        val fresh = incoming.subList(newStart, newEnd)
        if (old.isEmpty() || fresh.isEmpty() || old == fresh) {
            result.addAll(old.ifEmpty { fresh })
            return
        }
        val left = old.joinToString(" ")
        val right = fresh.joinToString(" ")
        // The shared anchor immediately before this gap may have been a
        // separate node: [A, BC] then [A, X, B, C]. Match the entire suffix.
        if (left.length >= MIN_WINDOW_OVERLAP && right.length > left.length &&
            right[right.length - left.length - 1] == ' ' && right.endsWith(left)
        ) {
            result.addAll(if (preferBrowserBlock(left, right)) fresh else old)
            return
        }
        if (fillsMiddle(left, right)) {
            result.addAll(fresh)
            return
        }
        result.addAll(old)
        if (fillsMiddle(right, left)) return
        var skip = sharedWindowBoundary(left, right)
        for (block in fresh) {
            if (skip >= block.length) {
                skip = (skip - block.length - 1).coerceAtLeast(0)
            } else {
                result.add(if (skip > 0) block.substring(skip).trimStart() else block)
                skip = 0
            }
        }
    }

    for ((index, text) in incoming.withIndex()) {
        val anchor = positions[text] ?: continue
        if (anchor < oldStart || counts[text] != 1) continue
        addGap(anchor, index)
        result.add(text)
        oldStart = anchor + 1
        newStart = index + 1
    }
    addGap(previous.size, incoming.size)
    return result
}

// A+B followed by B+C, possibly with different paragraph boundaries. Require a
// long verbatim match at word boundaries, never fuzzy-match a name or a quote.
private const val MIN_WINDOW_OVERLAP = 96

// Sometimes a single traversal already includes two overlapping groups. Do
// not change full containment here: one group may be a truncated paragraph.
private fun removeAdjacentOverlaps(blocks: List<String>): List<String> {
    if (blocks.size < 2) return blocks
    var changed: MutableList<String>? = null
    for (i in 1 until blocks.size) {
        val left = blocks[i - 1]
        val right = blocks[i]
        val overlap = sharedWindowBoundary(left, right)
        if (overlap > 0 && overlap < minOf(left.length, right.length)) {
            if (changed == null) changed = blocks.toMutableList()
            changed[i] = right.substring(overlap).trimStart()
        }
    }
    return changed ?: blocks
}

private fun sharedWindowBoundary(left: String, right: String): Int {
    if (minOf(left.length, right.length) < MIN_WINDOW_OVERLAP) return 0
    val prefix = right.take(MIN_WINDOW_OVERLAP)
    var start = left.indexOf(prefix, maxOf(0, left.length - right.length))
    while (start >= 0) {
        val length = left.length - start
        if ((start == 0 || left[start - 1] == ' ') &&
            (length == right.length || right[length] == ' ') &&
            left.regionMatches(start, right, 0, length)
        ) return length
        start = left.indexOf(prefix, start + 1)
    }
    return 0
}

// A single accessibility node can contain both sides of a gap. Require every
// character of the older text to match, split across two substantial anchors.
private fun fillsMiddle(shorter: String, longer: String): Boolean {
    if (shorter.length < 2 * MIN_WINDOW_OVERLAP || shorter.length >= longer.length) return false
    var prefix = 0
    while (prefix < shorter.length && shorter[prefix] == longer[prefix]) prefix++
    if (prefix < MIN_WINDOW_OVERLAP) return false
    val split = minOf(prefix, shorter.length - MIN_WINDOW_OVERLAP)
    return shorter.regionMatches(split, longer, longer.length - shorter.length + split, shorter.length - split)
}
