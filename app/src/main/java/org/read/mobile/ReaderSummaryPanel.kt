package org.read.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ReaderSummaryPanel(
    document: ReaderDocument,
    uiState: PdfReaderUiState,
    installedModels: List<InstalledCleanupModelInfo>,
    selectedModelId: String?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    saved: Boolean,
    onToggleSaved: () -> Unit,
    onRefreshArticle: () -> Unit,
    onGenerate: (Boolean) -> Unit,
    onChooseModel: () -> Unit,
    isSpeakingSummary: Boolean,
    onToggleListenToSummary: () -> Unit,
    diagnostics: @Composable () -> Unit,
    onSectionSelected: (Int) -> Unit,
    warnings: Set<ExtractionWarning> = emptySet(),
    onRestore: (Int) -> Unit = {}
) {
    val title = document.opening.headline ?: stringResource(R.string.label_summary_section)
    val link = remember(document.sourceLabel) { summarySourceLink(document.sourceLabel) }
    val savedSummary = document.summary?.takeIf { it.text.isNotBlank() }
    val active = uiState.isGeneratingSummary && uiState.summarySource == document.sourceLabel &&
        uiState.summaryRevision == document.revision
    val models = remember(installedModels, selectedModelId, savedSummary, active,
        uiState.summaryActiveModelStorageKey, uiState.summaryExecutionBackendLabel) {
        summaryModelLabels(installedModels, selectedModelId, savedSummary, active,
            uiState.summaryActiveModelStorageKey, uiState.summaryExecutionBackendLabel)
    }
    val action = summaryAction(expanded, savedSummary != null, active, models.next != null)
    val duration = savedSummary?.generationDurationMs?.let(::formatSummaryGenerationDuration)
    val savedInfo = listOfNotNull(models.saved, duration)
        .joinToString(" \u00b7 ")
    val actionInfo = when (action) {
        SummaryAction.Show -> savedInfo
        SummaryAction.ChooseModel -> stringResource(R.string.summary_choose_model_hint)
        else -> models.next.orEmpty()
    }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant

    val canExpand = expanded || active || savedSummary != null || document.metadataBlocks.isNotEmpty() ||
        document.cleanupDiagnostics != null || document.presentation != null
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.4f
    val summaryBlue = if (dark) Color(0xFF8EAEDE) else Color(0xFF5378AA)
    val actionSurface = lerp(colors.surface, summaryBlue, if (dark) 0.23f else 0.19f)
    val summarySurface = lerp(colors.surface, summaryBlue, 0.06f)
    OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column {
            val hasContents = document.sections.isNotEmpty()
            val titleActions: @Composable () -> Unit = {
                if (link != null && document.kind == DocumentKind.WEB) {
                    IconButton(onClick = onRefreshArticle, enabled = !uiState.isLoading) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.action_refresh_article),
                            tint = secondary, modifier = Modifier.size(20.dp))
                    }
                }
                IconButton(onClick = onToggleSaved) {
                    Icon(if (saved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        stringResource(if (saved) R.string.action_remove_from_to_read else R.string.action_add_to_to_read),
                        tint = if (saved) colors.primary else secondary, modifier = Modifier.size(20.dp))
                }
            }
            Column(Modifier.fillMaxWidth().titlePanelWash(colors.surface)
                .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = if (hasContents) 0.dp else 10.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f).padding(top = 4.dp, end = if (hasContents) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        link?.let { source ->
                            val styles = TextLinkStyles(style = SpanStyle(color = colors.primary,
                                textDecoration = TextDecoration.Underline))
                            Text(buildAnnotatedString {
                                withLink(LinkAnnotation.Url(source.url, styles)) { append(source.label) }
                            }, style = MaterialTheme.typography.labelMedium)
                        }
                        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge.copy(
                            fontFamily = FontFamily.Serif, fontSize = 20.sp, lineHeight = 24.sp),
                            maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
                    }
                    if (!hasContents) titleActions()
                }
                if (hasContents) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { ReaderContentsButton(document, onSectionSelected) }
                        titleActions()
                    }
                }
            }
            ArticleQualityRow(document, warnings, onRestore,
                onRefreshArticle.takeIf { link != null && document.kind == DocumentKind.WEB && !uiState.isLoading })
            HorizontalDivider(color = lerp(actionSurface, summaryBlue, 0.42f))
            Row(Modifier.fillMaxWidth().background(actionSurface),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = !active, role = Role.Button) {
                    when (action) {
                        SummaryAction.Generate, SummaryAction.Refresh -> {
                            if (!expanded) onToggleExpanded()
                            onGenerate(action == SummaryAction.Refresh)
                        }
                        SummaryAction.Show -> onToggleExpanded()
                        SummaryAction.ChooseModel -> onChooseModel()
                        SummaryAction.Generating -> Unit
                    }
                }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(28.dp).background(lerp(actionSurface, summaryBlue, 0.22f), RoundedCornerShape(7.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Rounded.Subject, contentDescription = null,
                            tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(when (action) {
                            SummaryAction.Generate -> R.string.action_summarize
                            SummaryAction.Show -> R.string.summary_show
                            SummaryAction.Refresh -> R.string.action_refresh_summary
                            SummaryAction.Generating -> R.string.label_summarizing
                            SummaryAction.ChooseModel -> R.string.summary_choose_model
                        }), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                        if (actionInfo.isNotBlank()) Text(actionInfo, style = MaterialTheme.typography.bodySmall, color = secondary)
                    }
                    if (action == SummaryAction.Show || !canExpand) {
                        Icon(if (action == SummaryAction.Show) Icons.Rounded.ExpandMore else Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
                    }
                }
                if (canExpand && action != SummaryAction.Show) IconButton(onClick = onToggleExpanded) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        stringResource(if (expanded) R.string.summary_collapse else R.string.summary_expand), tint = secondary)
                }
            }
            if (expanded || active) Column(Modifier.fillMaxWidth().background(summarySurface)
                .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (active) SummaryProgressIndicator(
                    label = uiState.summaryProgressLabel ?: stringResource(R.string.label_summarizing),
                    progressPercent = uiState.summaryProgressPercent, etaSeconds = uiState.summaryProgressEtaSeconds)
                if (expanded) {
                    val body = if (active) uiState.summaryDraftText else savedSummary?.text
                    if (!body.isNullOrBlank()) {
                        if (!active) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(when {
                                    models.saved != null && models.saved != models.next -> stringResource(R.string.summary_generated_with, savedInfo)
                                    duration != null -> stringResource(R.string.label_summary_generation_time, duration)
                                    else -> stringResource(R.string.label_summary_section)
                                },
                                    Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = secondary)
                                TextButton(onClick = onToggleListenToSummary) {
                                    Icon(if (isSpeakingSummary) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, null)
                                    Text(stringResource(if (isSpeakingSummary) R.string.action_stop_summary_speech
                                        else R.string.action_listen_to_summary))
                                }
                            }
                        }
                        SummaryBodyText(body, MaterialTheme.colorScheme.onSurface)
                    }
                    diagnostics()
                    document.metadataBlocks.filterNot { it.text.equals(title, true) }.forEach {
                        Text(it.text, style = MaterialTheme.typography.bodySmall, color = secondary)
                    }
                }
            }
        }
    }
}

// A quiet waterline on the title only; the action strip keeps its usual control color.
private fun Modifier.titlePanelWash(surface: Color) = clipToBounds().drawWithCache {
    val dark = surface.luminance() < 0.4f
    val seaGlass = if (dark) Color(0xFF83C8BC) else Color(0xFF408C83)
    val wash = Brush.horizontalGradient(listOf(
        lerp(surface, seaGlass, 0.07f), lerp(surface, seaGlass, 0.20f)))
    val ink = seaGlass.copy(alpha = if (dark) 0.13f else 0.14f)
    val center = Offset(size.width + 16.dp.toPx(), size.height + 24.dp.toPx())
    val ripple = Stroke(width = 1.dp.toPx())
    onDrawBehind {
        drawRect(wash)
        for (radius in 48..108 step 20) drawCircle(ink, radius.dp.toPx(), center, style = ripple)
    }
}
