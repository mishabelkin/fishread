package org.read.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistAddCheck
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete as OutlinedDelete
import androidx.compose.material.icons.outlined.Edit as OutlinedEdit
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Search
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// --- History -----------------------------------------------------------------

internal enum class HistoryDateBucket { TODAY, YESTERDAY, THIS_WEEK, EARLIER }

// Calendar-day buckets in the device's time zone ("Yesterday" means the
// previous calendar day, not "24-48 hours ago").
internal fun historyDateBucketForHeuristics(
    openedAtMs: Long,
    nowMs: Long,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault()
): HistoryDateBucket {
    val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val opened = java.time.Instant.ofEpochMilli(openedAtMs).atZone(zone).toLocalDate()
    val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(opened, today)
    return when {
        daysAgo <= 0L -> HistoryDateBucket.TODAY
        daysAgo == 1L -> HistoryDateBucket.YESTERDAY
        daysAgo < 7L -> HistoryDateBucket.THIS_WEEK
        else -> HistoryDateBucket.EARLIER
    }
}

// "nytimes.com" for web pages; null for local files and captured text.
internal fun historySourceHostForHeuristics(sourceLabel: String): String? {
    if (!sourceLabel.startsWith("http://") && !sourceLabel.startsWith("https://")) {
        return null
    }
    val host = runCatching { java.net.URI(sourceLabel).host }.getOrNull()
        ?.lowercase(java.util.Locale.US)
        ?.removePrefix("www.")
        ?.removePrefix("m.")
        ?.takeIf { it.isNotBlank() }
    return host
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderHistoryTypeSelector(
    selectedKind: DocumentKind,
    onSelectKind: (DocumentKind) -> Unit,
    pdfCount: Int = 0,
    webCount: Int = 0
) {
    val options = listOf(
        Triple(DocumentKind.WEB, stringResource(R.string.history_web_pages), webCount),
        Triple(DocumentKind.PDF, stringResource(R.string.history_pdfs), pdfCount)
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (kind, label, count) ->
            SegmentedButton(
                selected = selectedKind == kind,
                onClick = { onSelectKind(kind) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                icon = {
                    SegmentedButtonDefaults.Icon(active = selectedKind == kind) {
                        Icon(
                            if (kind == DocumentKind.WEB) Icons.Rounded.Language else Icons.Rounded.PictureAsPdf,
                            contentDescription = null,
                            modifier = Modifier.size(SegmentedButtonDefaults.IconSize)
                        )
                    }
                }
            ) {
                Text(
                    if (count > 0) "$label  $count" else label,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun ReaderHistorySection(
    title: String,
    items: List<HistoryEntry>,
    onOpen: (HistoryEntry) -> Unit,
    onDelete: (HistoryEntry) -> Unit,
    bookmarksBySource: Map<String, List<BookmarkEntry>>,
    readingListBySource: Map<String, ReadingListEntry>,
    onOpenBookmark: (BookmarkEntry) -> Unit,
    onDeleteBookmark: (BookmarkEntry) -> Unit,
    onToggleReadingList: (HistoryEntry) -> Unit
) {
    if (items.isEmpty()) {
        return
    }
    val nowMs = remember(items) { System.currentTimeMillis() }
    val groups = remember(items, nowMs) {
        items
            .sortedByDescending { it.openedAt }
            .groupBy { historyDateBucketForHeuristics(it.openedAt, nowMs) }
            .toSortedMap()
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        groups.forEach { (bucket, entries) ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        when (bucket) {
                            HistoryDateBucket.TODAY -> R.string.history_group_today
                            HistoryDateBucket.YESTERDAY -> R.string.history_group_yesterday
                            HistoryDateBucket.THIS_WEEK -> R.string.history_group_this_week
                            HistoryDateBucket.EARLIER -> R.string.history_group_earlier
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 4.dp)
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp
                ) {
                    Column {
                        entries.forEachIndexed { index, item ->
                            HistoryEntryRow(
                                item = item,
                                nowMs = nowMs,
                                bookmarks = bookmarksBySource[item.sourceLabel].orEmpty(),
                                inReadingList = readingListBySource[item.sourceLabel] != null,
                                onOpen = { onOpen(item) },
                                onDelete = { onDelete(item) },
                                onOpenBookmark = onOpenBookmark,
                                onDeleteBookmark = onDeleteBookmark,
                                onToggleReadingList = { onToggleReadingList(item) }
                            )
                            if (index < entries.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 68.dp, end = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// Pages without a usable headline get their address as the title
// ("news.google.com/read/CBMi..."), which tells the user nothing.
internal fun looksLikeUrlTitle(title: String): Boolean {
    val trimmed = title.trim()
    return trimmed.isNotEmpty() &&
        !trimmed.contains(' ') &&
        (trimmed.startsWith("http://") || trimmed.startsWith("https://") ||
            Regex("""^[a-z0-9.-]+\.[a-z]{2,}/""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed))
}

@Composable
private fun HistoryEntryRow(
    item: HistoryEntry,
    nowMs: Long,
    bookmarks: List<BookmarkEntry>,
    inReadingList: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onOpenBookmark: (BookmarkEntry) -> Unit,
    onDeleteBookmark: (BookmarkEntry) -> Unit,
    onToggleReadingList: () -> Unit
) {
    val host = historySourceHostForHeuristics(item.sourceLabel)
    val isCaptured = ReaderAccessibilityIntents.isCapturedTextSourceLabel(item.sourceLabel)
    val whenLabel = android.text.format.DateUtils.getRelativeTimeSpanString(
        item.openedAt,
        nowMs,
        android.text.format.DateUtils.MINUTE_IN_MILLIS,
        android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE
    ).toString()
    val capturedFallbackTitle = stringResource(R.string.captured_text_fallback)
    val sourceLabel = when {
        host != null -> host
        item.kind == DocumentKind.PDF -> stringResource(R.string.history_pdf_label)
        // Captured text has no source to name; the icon already says what it is.
        else -> null
    }
    // Captures without a detectable headline are all titled "Captured text";
    // the opening line of the text tells them apart.
    val displayTitle = if (
        (item.title.equals(capturedFallbackTitle, ignoreCase = true) || looksLikeUrlTitle(item.title)) &&
        item.summary.isNotBlank() &&
        !item.summary.equals(item.title, ignoreCase = true)
    ) {
        item.summary
    } else {
        item.title
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        when {
                            item.kind == DocumentKind.PDF -> Icons.Rounded.PictureAsPdf
                            isCaptured -> Icons.Rounded.ContentPaste
                            else -> Icons.Rounded.Language
                        },
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    listOfNotNull(sourceLabel, whenLabel).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            IconButton(onClick = onToggleReadingList, modifier = Modifier.size(40.dp)) {
                Icon(
                    if (inReadingList) Icons.AutoMirrored.Rounded.PlaylistAddCheck
                    else Icons.AutoMirrored.Rounded.PlaylistAdd,
                    contentDescription = stringResource(
                        if (inReadingList) R.string.action_remove_from_to_read else R.string.action_add_to_to_read
                    ),
                    tint = if (inReadingList) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Outlined.OutlinedDelete,
                    contentDescription = stringResource(R.string.action_remove_from_history),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (bookmarks.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(start = 54.dp, top = 6.dp, end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                bookmarks.take(3).forEach { bookmark ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenBookmark(bookmark) }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Bookmark,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            bookmark.label ?: bookmark.sectionHeading ?: bookmark.snippet,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(
                            onClick = { onDeleteBookmark(bookmark) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_delete_bookmark),
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                if (bookmarks.size > 3) {
                    Text(
                        stringResource(R.string.label_bookmarks_more, bookmarks.size - 3),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 26.dp)
                    )
                }
            }
        }
    }
}

// --- Shared pieces for To read / Bookmarks (same look as History) -----------

@Composable
private fun LibraryGroupHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp)
    )
}

@Composable
private fun LibraryGroupCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column { content() }
    }
}

@Composable
private fun LibraryRowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 68.dp, end = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    )
}

@Composable
private fun LibraryIconTile(kind: DocumentKind, sourceLabel: String, dimmed: Boolean = false) {
    Surface(
        modifier = Modifier.size(40.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (dimmed) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                when {
                    kind == DocumentKind.PDF -> Icons.Rounded.PictureAsPdf
                    ReaderAccessibilityIntents.isCapturedTextSourceLabel(sourceLabel) -> Icons.Rounded.ContentPaste
                    else -> Icons.Rounded.Language
                },
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun relativeTimeLabel(timeMs: Long, nowMs: Long): String =
    android.text.format.DateUtils.getRelativeTimeSpanString(
        timeMs,
        nowMs,
        android.text.format.DateUtils.MINUTE_IN_MILLIS,
        android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE
    ).toString()

// --- To read -----------------------------------------------------------------

@Composable
fun ReaderReadingListSection(
    items: List<ReadingListEntry>,
    currentDocumentSourceLabel: String?,
    onOpen: (ReadingListEntry) -> Unit,
    onToggleDone: (ReadingListEntry) -> Unit,
    onRemove: (ReadingListEntry) -> Unit
) {
    val toRead = items.filterNot { it.isDone }
    val done = items.filter { it.isDone }
    val nowMs = remember(items) { System.currentTimeMillis() }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            stringResource(R.string.reading_list_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        listOf(
            R.string.reading_list_group_to_read to toRead,
            R.string.reading_list_group_done to done
        ).filter { it.second.isNotEmpty() }.forEach { (titleRes, groupItems) ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryGroupHeader("${stringResource(titleRes)}  ${groupItems.size}")
                LibraryGroupCard {
                    groupItems.forEachIndexed { index, item ->
                        ReadingListRow(
                            item = item,
                            nowMs = nowMs,
                            isCurrent = item.sourceLabel == currentDocumentSourceLabel,
                            onOpen = { onOpen(item) },
                            onToggleDone = { onToggleDone(item) },
                            onRemove = { onRemove(item) }
                        )
                        if (index < groupItems.lastIndex) {
                            LibraryRowDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadingListRow(
    item: ReadingListEntry,
    nowMs: Long,
    isCurrent: Boolean,
    onOpen: () -> Unit,
    onToggleDone: () -> Unit,
    onRemove: () -> Unit
) {
    val host = historySourceHostForHeuristics(item.sourceLabel)
    val capturedFallbackTitle = stringResource(R.string.captured_text_fallback)
    val title = if (
        (item.title.equals(capturedFallbackTitle, ignoreCase = true) || looksLikeUrlTitle(item.title)) &&
        item.summary.isNotBlank()
    ) {
        item.summary
    } else {
        item.title
    }
    val meta = listOfNotNull(
        host ?: if (item.kind == DocumentKind.PDF) stringResource(R.string.history_pdf_label) else null,
        stringResource(R.string.reading_list_added_ago, relativeTimeLabel(item.addedAt, nowMs)),
        if (isCurrent) stringResource(R.string.label_open_now) else null
    ).joinToString(" · ")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LibraryIconTile(item.kind, item.sourceLabel, dimmed = item.isDone)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (item.isDone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                meta,
                style = MaterialTheme.typography.bodySmall,
                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (!item.isDone && title != item.summary && item.summary.isNotBlank()) {
                Text(
                    item.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        IconButton(onClick = onToggleDone, modifier = Modifier.size(40.dp)) {
            Icon(
                if (item.isDone) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = stringResource(
                    if (item.isDone) R.string.action_mark_not_done else R.string.action_mark_done
                ),
                tint = if (item.isDone) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(40.dp)) {
            Icon(
                Icons.Outlined.OutlinedDelete,
                contentDescription = stringResource(R.string.action_remove_from_to_read),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// --- Bookmarks ---------------------------------------------------------------

@Composable
fun ReaderBookmarksSection(
    bookmarks: List<BookmarkEntry>,
    currentDocumentSourceLabel: String?,
    onOpenBookmark: (BookmarkEntry) -> Unit,
    onDeleteBookmark: (BookmarkEntry) -> Unit,
    onRenameBookmark: (BookmarkEntry, String) -> Unit
) {
    if (bookmarks.isEmpty()) {
        return
    }

    var bookmarkSearchQuery by remember { mutableStateOf("") }
    val filteredBookmarks = remember(bookmarks, bookmarkSearchQuery) {
        val query = bookmarkSearchQuery.trim()
        if (query.isBlank()) {
            bookmarks
        } else {
            val normalizedQuery = query.lowercase()
            bookmarks.filter { bookmark ->
                bookmark.documentTitle.lowercase().contains(normalizedQuery) ||
                    (bookmark.label?.lowercase()?.contains(normalizedQuery) == true) ||
                    bookmark.snippet.lowercase().contains(normalizedQuery)
            }
        }
    }
    val groupedBookmarks = remember(filteredBookmarks, currentDocumentSourceLabel) {
        filteredBookmarks
            .sortedByDescending { it.createdAt }
            .groupBy { it.sourceLabel }
            .values
            .map { group ->
                group.sortedWith(
                    compareBy<BookmarkEntry> { it.blockIndex }
                        .thenBy { it.charOffset }
                        .thenByDescending { it.createdAt }
                )
            }
            .sortedWith(
                compareByDescending<List<BookmarkEntry>> { it.firstOrNull()?.sourceLabel == currentDocumentSourceLabel }
                    .thenByDescending { group -> group.maxOfOrNull { it.createdAt } ?: 0L }
            )
    }
    val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
    var editingBookmark by remember { mutableStateOf<BookmarkEntry?>(null) }
    var bookmarkLabelDraft by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = bookmarkSearchQuery,
            onValueChange = { bookmarkSearchQuery = it.take(80) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = if (bookmarkSearchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { bookmarkSearchQuery = "" }) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear_search))
                    }
                }
            } else {
                null
            },
            placeholder = { Text(stringResource(R.string.bookmark_search_placeholder)) }
        )

        if (filteredBookmarks.isEmpty()) {
            Text(
                stringResource(R.string.bookmarks_no_matches),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            )
        }

        groupedBookmarks.forEach { documentBookmarks ->
            val first = documentBookmarks.first()
            val sourceLabel = first.sourceLabel
            val isCurrentDocument = sourceLabel == currentDocumentSourceLabel
            // Searching expands every match; otherwise the current document starts open.
            val isExpanded = expandedGroups[sourceLabel]
                ?: (isCurrentDocument || bookmarkSearchQuery.isNotBlank())
            val host = historySourceHostForHeuristics(sourceLabel)
            val meta = listOfNotNull(
                pluralStringResource(R.plurals.bookmark_count, documentBookmarks.size, documentBookmarks.size),
                host,
                if (isCurrentDocument) stringResource(R.string.label_open_now) else null
            ).joinToString(" · ")

            val single = documentBookmarks.size == 1
            LibraryGroupCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // One bookmark: the card IS the bookmark; no expand step.
                        .clickable {
                            if (single) onOpenBookmark(first) else expandedGroups[sourceLabel] = !isExpanded
                        }
                        .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LibraryIconTile(
                        kind = if (sourceLabel.endsWith(".pdf", ignoreCase = true) ||
                            sourceLabel.startsWith("content://") ||
                            sourceLabel.startsWith("file://")
                        ) DocumentKind.PDF else DocumentKind.WEB,
                        sourceLabel = sourceLabel
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            first.documentTitle,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isCurrentDocument) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                        if (single) {
                            Row(
                                modifier = Modifier.padding(top = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.Bookmark,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    first.label ?: first.snippet,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (single) {
                        IconButton(
                            onClick = {
                                editingBookmark = first
                                bookmarkLabelDraft = first.label ?: ""
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                Icons.Outlined.OutlinedEdit,
                                contentDescription = stringResource(R.string.action_rename_bookmark),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { onDeleteBookmark(first) }, modifier = Modifier.size(40.dp)) {
                            Icon(
                                Icons.Outlined.OutlinedDelete,
                                contentDescription = stringResource(R.string.action_delete_bookmark),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Icon(
                            if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = stringResource(
                                if (isExpanded) R.string.action_collapse_bookmarks else R.string.action_expand_bookmarks
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                    }
                }

                if (!single && isExpanded) {
                    documentBookmarks.forEach { bookmark ->
                        LibraryRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenBookmark(bookmark) }
                                .padding(start = 26.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Bookmark,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(24.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    bookmark.label ?: bookmark.snippet,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    buildString {
                                        append(
                                            bookmark.sectionHeading ?: stringResource(
                                                R.string.label_position_fallback,
                                                bookmark.blockIndex + 1
                                            )
                                        )
                                        if (!bookmark.label.isNullOrBlank()) {
                                            append(" · ")
                                            append(bookmark.snippet)
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = {
                                    editingBookmark = bookmark
                                    bookmarkLabelDraft = bookmark.label ?: ""
                                },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.OutlinedEdit,
                                    contentDescription = stringResource(R.string.action_rename_bookmark),
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                onClick = { onDeleteBookmark(bookmark) },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.OutlinedDelete,
                                    contentDescription = stringResource(R.string.action_delete_bookmark),
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    editingBookmark?.let { bookmark ->
        AlertDialog(
            onDismissRequest = { editingBookmark = null },
            title = { Text(stringResource(R.string.dialog_rename_bookmark)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        bookmark.snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedTextField(
                        value = bookmarkLabelDraft,
                        onValueChange = { bookmarkLabelDraft = it.take(80) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.dialog_bookmark_label)) },
                        placeholder = { Text(stringResource(R.string.dialog_bookmark_label_placeholder)) }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRenameBookmark(bookmark, bookmarkLabelDraft)
                        editingBookmark = null
                    }
                ) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { editingBookmark = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
fun LibraryEmptyState(title: String, description: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Text(
            description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}
