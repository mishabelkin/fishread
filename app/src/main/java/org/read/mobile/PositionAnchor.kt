package org.read.mobile

import org.json.JSONObject

// Persist bounded context, not a second copy of the paragraph. Capturing the
// text at checkpoint time also covers disposal of an old view after a refresh.
internal data class PositionAnchor(val before: String, val after: String) {
    fun locate(document: ReaderDocument): SpeechPlace? {
        val full = before + after
        val candidates = listOf(
            full to before.length,
            after to 0,
            before to before.length,
            after.take(24) to 0
        ).distinct().sortedByDescending { it.first.length }
        for ((text, offset) in candidates) {
            if (text.length < 12) continue
            var match: SpeechPlace? = null
            for ((index, block) in document.displayBlocks.withIndex()) {
                val start = block.text.indexOf(text)
                if (start < 0) continue
                if (match != null || block.text.indexOf(text, start + 1) >= 0) return null
                match = SpeechPlace(index, start + offset)
            }
            if (match != null) return match
        }
        return null
    }

    companion object {
        fun at(document: ReaderDocument, place: SpeechPlace): PositionAnchor? {
            val text = document.displayBlocks.getOrNull(place.blockIndex)?.text ?: return null
            val pos = place.charOffset.coerceIn(0, text.length)
            return PositionAnchor(text.substring(maxOf(0, pos - 48), pos), text.substring(pos, minOf(text.length, pos + 64)))
        }
    }
}

internal fun JSONObject.withAnchor(document: ReaderDocument?, place: SpeechPlace): JSONObject {
    if (document == null) return this
    val anchor = PositionAnchor.at(document, place) ?: return this
    return put("revision", document.revision).put("before", anchor.before).put("after", anchor.after)
}

internal fun JSONObject.restorePlace(document: ReaderDocument?, previous: SpeechPlace): SpeechPlace {
    if (document == null || document.displayBlocks.isEmpty() || optString("revision") == document.revision) return previous
    val anchor = PositionAnchor(optString("before"), optString("after"))
    val found = anchor.locate(document) ?: previous
    val index = found.blockIndex.coerceIn(0, document.displayBlocks.lastIndex)
    return SpeechPlace(index, found.charOffset.coerceIn(0, (document.displayBlocks[index].text.length - 1).coerceAtLeast(0)))
}
