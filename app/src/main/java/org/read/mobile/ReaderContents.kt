package org.read.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

@Composable
internal fun ReaderContentsButton(document: ReaderDocument, onSectionSelected: (Int) -> Unit) {
    var open by remember(document.sourceLabel, document.revision) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Icon(Icons.AutoMirrored.Rounded.List, null, Modifier.size(20.dp))
        Text(stringResource(R.string.reader_contents), Modifier.padding(start = 6.dp))
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }) {
            ReaderContentsList(document.sections, onDismiss = { open = false }) { blockIndex ->
                open = false
                onSectionSelected(blockIndex)
            }
        }
    }
}

@Composable
internal fun ReaderContentsList(
    sections: List<ReaderSection>,
    onDismiss: () -> Unit,
    onSectionSelected: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surface) {
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            Row(Modifier.fillMaxWidth().background(colors.secondaryContainer.copy(alpha = 0.55f))
                .padding(start = 20.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.reader_contents), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Serif)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.reader_close_contents),
                        modifier = Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                itemsIndexed(sections, key = { _, section -> section.blockIndex }) { index, section ->
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                        onSectionSelected(section.blockIndex)
                    }.heightIn(min = 50.dp).padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text((index + 1).toString(), Modifier.widthIn(min = 24.dp),
                            color = colors.primary, style = MaterialTheme.typography.labelMedium)
                        Text(section.title, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}
