package org.read.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.BookmarkRemove
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import java.net.URI

internal data class ReaderMenuLink(val label: String, val site: String, val url: String)

internal fun readerMenuLinkAt(block: ReaderBlock, offset: Int): ReaderMenuLink? {
    val link = block.links.firstOrNull { offset >= it.start && offset < it.end } ?: return null
    if (link.start < 0 || link.end > block.text.length || !safeReaderUrl(link.url)) return null
    val site = URI(link.url).rawAuthority.removePrefix("www.")
    return ReaderMenuLink(block.text.substring(link.start, link.end), site, link.url)
}

internal data class LinkMenuPosition(
    val press: IntOffset, val gap: Int, val topInset: Int, val bottomInset: Int
) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
        layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val left = gap
        val right = (windowSize.width - popupContentSize.width - gap).coerceAtLeast(left)
        val top = topInset + gap
        val bottom = (windowSize.height - bottomInset - gap - popupContentSize.height).coerceAtLeast(top)
        val above = press.y - popupContentSize.height - gap
        val y = if (above >= top) above else press.y + gap
        return IntOffset((press.x - popupContentSize.width / 2).coerceIn(left, right), y.coerceIn(top, bottom))
    }
}

@Composable
internal fun ReaderLinkMenu(
    link: ReaderMenuLink, anchor: IntOffset, word: String?, hasBookmark: Boolean,
    onOpen: () -> Unit, onBookmark: () -> Unit, onPronunciation: () -> Unit,
    onReport: (() -> Unit)?, onDismiss: () -> Unit
) {
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing
    val position = LinkMenuPosition(anchor, with(density) { 12.dp.roundToPx() },
        insets.getTop(density), insets.getBottom(density))
    val config = LocalConfiguration.current
    val openLabel = stringResource(R.string.action_open_web_link)
    Popup(position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Surface(
            modifier = Modifier.width((config.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 278.dp))
                .heightIn(max = (config.screenHeightDp.dp - 32.dp).coerceAtLeast(48.dp))
                .semantics { paneTitle = openLabel },
            shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // The preview is one opening action, not a URL and a second tiny tap target.
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer)
                    .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
                    .padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(link.label, style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(5.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(link.site, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.StartEllipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        Text(openLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        Icon(Icons.Rounded.OpenInNew, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                LinkMenuAction(if (hasBookmark) Icons.Rounded.BookmarkRemove else Icons.Rounded.BookmarkAdd,
                    stringResource(if (hasBookmark) R.string.action_remove_bookmark_here else R.string.action_bookmark_here), onBookmark)
                if (word != null) LinkMenuAction(Icons.Rounded.RecordVoiceOver,
                    stringResource(R.string.link_menu_pronounce_word, word), onPronunciation)
                if (onReport != null) LinkMenuAction(Icons.Rounded.Flag, stringResource(R.string.report_junk), onReport)
            }
        }
    }
}

@Composable
private fun LinkMenuAction(icon: ImageVector, label: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action).heightIn(min = 48.dp)
        .padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
