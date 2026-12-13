package org.read.mobile

import java.security.MessageDigest

// Source labels identify the article. This key identifies the text and block
// coordinates the user actually sees; adding a summary must not restart speech.
internal fun textRevision(blocks: List<ReaderBlock>, firstBodyIndex: Int): String {
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update("$firstBodyIndex:".toByteArray())
    for (block in blocks) {
        // A refreshed article may now distinguish quotations without changing the words.
        hash.update((block.type.ordinal + if (block.isQuote) 128 else 0).toByte())
        hash.update("${block.text.length}:".toByteArray())
        hash.update(block.text.toByteArray())
    }
    val digits = "0123456789abcdef"
    return buildString(64) {
        for (byte in hash.digest()) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}

internal fun ReaderDocument?.matchesRevision(other: ReaderDocument): Boolean =
    this != null && sourceLabel == other.sourceLabel && revision == other.revision

internal fun ReaderDocument.isMuchShorterThan(saved: ReaderDocument): Boolean {
    if (kind != DocumentKind.WEB || saved.kind != kind || sourceLabel != saved.sourceLabel) return false
    val oldSize = saved.bodyBlocks.sumOf { it.text.length }
    val newSize = bodyBlocks.sumOf { it.text.length }
    return oldSize >= 800 && newSize * 2L < oldSize
}

internal fun ReaderDocument.reconcileWith(saved: ReaderDocument?): ReaderDocument {
    if (saved == null || saved.sourceLabel != sourceLabel || kind != saved.kind) return this
    if (isMuchShorterThan(saved)) return saved
    if (blocks.size != saved.blocks.size) return restoreReportsFrom(saved)
    if (blocks.indices.any { blocks[it].text != saved.blocks[it].text || blocks[it].type != saved.blocks[it].type }) {
        return restoreReportsFrom(saved)
    }
    // A plain capture can lose the markup of an otherwise identical paragraph.
    val restored = copy(
        blocks = blocks.mapIndexed { index, block ->
            val previous = saved.blocks[index]
            block.copy(links = block.links.ifEmpty { previous.links }, isQuote = block.isQuote || previous.isQuote)
        },
        presentation = presentation ?: saved.presentation,
        cleanupDiagnostics = cleanupDiagnostics ?: saved.cleanupDiagnostics
    ).restoreReportsFrom(saved)
    return if (restored.revision == saved.revision && summary == null) restored.copy(summary = saved.summary) else restored
}
