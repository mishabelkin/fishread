package org.read.mobile

import java.net.URI

internal data class SummarySourceLink(val label: String, val url: String)

internal fun summarySourceLink(source: String): SummarySourceLink? {
    val url = source.trim()
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
    val host = uri.host?.removePrefix("www.") ?: return null
    return SummarySourceLink(host, url)
}

internal enum class SummaryAction { Generate, Show, Refresh, Generating, ChooseModel }

internal fun summaryAction(expanded: Boolean, hasSummary: Boolean, generating: Boolean, hasModel: Boolean) = when {
    generating -> SummaryAction.Generating
    hasSummary && !expanded -> SummaryAction.Show
    !hasModel -> SummaryAction.ChooseModel
    hasSummary -> SummaryAction.Refresh
    else -> SummaryAction.Generate
}

internal data class SummaryModelLabels(val next: String?, val saved: String?)

internal fun summaryModelLabels(
    installed: List<InstalledCleanupModelInfo>, selectedId: String?, saved: ReaderSummary?,
    generating: Boolean, activeId: String?, actualBackend: String?
): SummaryModelLabels {
    fun name(id: String, info: InstalledCleanupModelInfo?) = info?.let(::discoverCleanupModel)?.displayName
        ?: cleanupModelDisplayName(info?.fileName ?: id.substringAfterLast('/'))
    fun label(model: String, backend: String?) = listOfNotNull(model, backend?.takeIf { it.isNotBlank() }).joinToString(" \u00b7 ")
    val selected = if (generating && activeId != null) {
        findInstalledCleanupModelInfo(installed, activeId)
    } else resolveInstalledCleanupModel(installed, selectedId)?.info
    val next = selected?.let { info ->
        val planned = when (discoverCleanupModel(info)?.runtimeSpec?.backendKind) {
            CleanupBackendKind.LiteRtLm -> liteRtBackendKeysForMode(SUMMARY_ACCELERATION_MODE, info.fileName)
                .joinToString(" \u2192 ", transform = ::liteRtBackendLabelForKey)
            CleanupBackendKind.MediaPipeTask -> "MediaPipe"
            null -> null
        }
        label(name(info.modelId, info), actualBackend.takeIf { generating } ?: planned)
    } ?: activeId?.takeIf { generating }?.let { label(name(it, null), actualBackend) }
    val previous = saved?.takeIf { it.modelId.isNotBlank() }?.let {
        label(name(it.modelId, findInstalledCleanupModelInfo(installed, it.modelId)), it.executionBackendLabel)
    }
    return SummaryModelLabels(next, previous)
}
