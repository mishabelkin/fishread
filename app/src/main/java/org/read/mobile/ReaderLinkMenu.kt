package org.read.mobile

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.graphics.Brush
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
internal fun ReaderTextMenu(
    anchor: IntOffset,
    word: String?,
    link: ReaderMenuLink?,
    hasBookmark: Boolean,
    onOpenLink: (String) -> Unit,
    onToggleBookmark: () -> Unit,
    onFixPronunciation: () -> Unit,
    onReport: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing
    val position = LinkMenuPosition(anchor, with(density) { 12.dp.roundToPx() },
        insets.getTop(density), insets.getBottom(density))
    val config = LocalConfiguration.current
    val maxHeight = config.screenHeightDp.dp - with(density) {
        (position.topInset + position.bottomInset).toDp()
    } - 24.dp
    val title = stringResource(R.string.reader_text_actions)
    Popup(position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        ReaderTextMenuContent(
            word, link, hasBookmark, onOpenLink, onToggleBookmark, onFixPronunciation, onReport,
            Modifier.width((config.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 252.dp))
                .heightIn(max = maxHeight.coerceAtLeast(48.dp)).semantics { paneTitle = title }
        )
    }
}

@Composable
internal fun ReaderTextMenuContent(
    word: String?,
    link: ReaderMenuLink?,
    hasBookmark: Boolean,
    onOpenLink: (String) -> Unit,
    onToggleBookmark: () -> Unit,
    onFixPronunciation: () -> Unit,
    onReport: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val line = colors.outline.copy(alpha = 0.38f)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, line),
        shadowElevation = 7.dp
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 3.dp)) {
            val label = link?.label ?: word
            if (!label.isNullOrBlank()) {
                val openLabel = stringResource(R.string.action_open_web_link)
                val action = if (link == null) Modifier else Modifier.clickable(
                    role = Role.Button, onClickLabel = openLabel
                ) { onOpenLink(link.url) }
                Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(
                    colors.secondaryContainer.copy(alpha = 0.65f), colors.tertiaryContainer.copy(alpha = 0.36f)
                ))).then(action).padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, style = type.titleMedium.copy(fontFamily = FontFamily.Serif,
                            fontSize = 18.sp, lineHeight = 22.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (link != null) Text(link.site, style = type.bodySmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.StartEllipsis)
                    }
                    if (link != null) Icon(Icons.Rounded.OpenInNew, null,
                        Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                }
                HorizontalDivider(color = line)
            }
            MenuAction(if (hasBookmark) Icons.Rounded.BookmarkRemove else Icons.Rounded.BookmarkAdd,
                stringResource(if (hasBookmark) R.string.action_remove_bookmark_here else R.string.action_bookmark_here),
                onToggleBookmark)
            if (word != null) MenuAction(Icons.Rounded.RecordVoiceOver,
                stringResource(R.string.action_fix_pronunciation), onFixPronunciation)
            if (onReport != null) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = line)
                MenuAction(Icons.Rounded.Flag, stringResource(R.string.report_junk), onReport, muted = true)
            }
        }
    }
}

@Composable
private fun MenuAction(icon: ImageVector, label: String, action: () -> Unit, muted: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action).heightIn(min = 48.dp)
        .padding(horizontal = 16.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = colors.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyMedium,
            color = if (muted) colors.onSurfaceVariant else colors.onSurface)
    }
}
