package org.read.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val JunkReason.label get() = when (this) {
    JunkReason.Navigation -> R.string.junk_navigation
    JunkReason.Advertisement -> R.string.junk_ad
    JunkReason.Caption -> R.string.junk_caption
    JunkReason.Other -> R.string.junk_other
}

private val ExtractionWarning.label get() = when (this) {
    ExtractionWarning.LimitedAccess -> R.string.extraction_access
    ExtractionWarning.Incomplete -> R.string.extraction_incomplete
    ExtractionWarning.Repeated -> R.string.extraction_repeated
    ExtractionWarning.PageControls -> R.string.extraction_controls
}

@Composable
internal fun ReportJunkDialog(text: String, onReport: (JunkReason) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.report_junk)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(text, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.report_junk_hint), Modifier.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (reason in JunkReason.entries) {
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onReport(reason) }
                        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(reason.label), Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                        Icon(Icons.Rounded.ChevronRight, null)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
internal fun ArticleQualityRow(
    document: ReaderDocument,
    warnings: Set<ExtractionWarning>,
    onRestore: (Int) -> Unit,
    onRefresh: (() -> Unit)?
) {
    if (warnings.isEmpty() && document.junkReports.isEmpty()) return
    var reviewing by remember(document.sourceLabel) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val hidden = stringResource(R.string.junk_hidden_count, document.junkReports.size)
    val label = listOfNotNull(warnings.firstOrNull()?.let { stringResource(it.label) },
        hidden.takeIf { document.junkReports.isNotEmpty() }).joinToString("  \u00b7  ")
    Row(Modifier.fillMaxWidth().background(colors.tertiaryContainer.copy(alpha = 0.36f))
        .clickable(role = Role.Button) { reviewing = true }
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (warnings.isEmpty()) Icons.Rounded.Flag else Icons.Rounded.Info, null, tint = colors.tertiary)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Icon(Icons.Rounded.ChevronRight, null, tint = colors.tertiary)
    }
    if (reviewing) {
        AlertDialog(
            onDismissRequest = { reviewing = false },
            title = { Text(stringResource(R.string.extraction_review)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (warning in warnings) Text(stringResource(warning.label), style = MaterialTheme.typography.titleSmall)
                    if (warnings.isNotEmpty()) Text(stringResource(R.string.extraction_hint))
                    if (document.junkReports.isNotEmpty()) Text(hidden, style = MaterialTheme.typography.titleMedium)
                    for ((index, reason) in document.junkReports.toSortedMap()) {
                        val block = document.unfilteredBlocks.getOrNull(index) ?: continue
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(reason.label), style = MaterialTheme.typography.labelMedium,
                                    color = colors.tertiary)
                                Text(block.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = { onRestore(index) }) { Text(stringResource(R.string.junk_restore)) }
                        }
                    }
                }
            },
            dismissButton = {
                if (warnings.isNotEmpty() && onRefresh != null) {
                    TextButton(onClick = { reviewing = false; onRefresh() }) {
                        Text(stringResource(R.string.action_refresh_article))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reviewing = false }) { Text(stringResource(R.string.action_done)) } }
        )
    }
}
