package org.read.mobile

import android.accessibilityservice.AccessibilityService
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

// The system owns the shortcut, so its click callback has no View or touch
// coordinates. Query System UI only at menu-open time, never during capture.
@Suppress("DEPRECATION")
internal fun AccessibilityService.shortcutBoundsOnScreen(): Rect? {
    val label = getString(R.string.accessibility_service_label)
    val titleId = resources.getIdentifier("accessibility_select_shortcut_menu_title", "string", "android")
    val systemShortcutTitle = if (titleId != 0) getString(titleId) else null
    val metrics = resources.displayMetrics
    val maxSingleButtonSize = (112 * metrics.density).toInt()
    val systemWindows = windows
    var compactShortcutWindow: Rect? = null
    val unnamedEdgeButtons = mutableListOf<Rect>()
    var navigationButton: Rect? = null
    try {
        for (window in systemWindows) {
            if (window.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            // Older System UI versions give the shortcut its own small window.
            // Never use a full-screen overlay's bounds as the button bounds.
            val title = window.title?.toString()
            val bounds = Rect().also(window::getBoundsInScreen)
            if (title != null && (title == label || title == systemShortcutTitle)) {
                if (bounds.width() in 1..maxSingleButtonSize && bounds.height() in 1..maxSingleButtonSize) {
                    compactShortcutWindow = bounds
                }
            }
            val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
            try {
                val pkg = root?.packageName?.toString()
                if (pkg != null && !pkg.endsWith(".systemui")) continue
                // Pixel System UI uses an untitled full-screen layer, but reports
                // only the fish's current touchable region as its accessibility bounds.
                if (title.isNullOrBlank() && isDockedShortcutRegion(bounds, metrics.widthPixels, metrics.density)) {
                    unnamedEdgeButtons += bounds
                }
                if (root == null || pkg == null) continue
                val shortcut = firstVisibleBounds(root.findAccessibilityNodeInfosByText(label)) {
                    it.contentDescription?.toString()?.contains(label, ignoreCase = true) == true ||
                        it.text?.toString() == label
                }
                if (shortcut != null && shortcut.width() <= maxSingleButtonSize && shortcut.height() <= maxSingleButtonSize) return shortcut
                if (navigationButton == null) {
                    navigationButton = firstVisibleBounds(root.findAccessibilityNodeInfosByViewId("$pkg:id/accessibility_button")) { true }
                }
            } finally {
                root?.recycle()
            }
        }
    } finally {
        systemWindows.forEach { it.recycle() }
    }
    return compactShortcutWindow ?: unnamedEdgeButtons.singleOrNull() ?: navigationButton
}

private fun isDockedShortcutRegion(bounds: Rect, screenWidth: Int, density: Float): Boolean {
    val width = bounds.width() / density
    val height = bounds.height() / density
    val edgeSlop = (16 * density).toInt()
    return height in 28f..112f && width in 12f..112f && width <= height * 1.6f &&
        (bounds.left in 0..edgeSlop || screenWidth - bounds.right in 0..edgeSlop)
}

@Suppress("DEPRECATION")
private inline fun firstVisibleBounds(nodes: List<AccessibilityNodeInfo>, matches: (AccessibilityNodeInfo) -> Boolean): Rect? {
    try {
        for (node in nodes) {
            if (node.isVisibleToUser && matches(node)) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (!bounds.isEmpty) return bounds
            }
        }
    } finally {
        nodes.forEach { it.recycle() }
    }
    return null
}

// All inputs and the result are in physical screen pixels (also in RTL).
internal fun shortcutMenuPosition(frame: Rect, button: Rect, width: Int, height: Int, gap: Int): Point {
    fun clampX(x: Int) = x.coerceIn(frame.left, maxOf(frame.left, frame.right - width))
    fun clampY(y: Int) = y.coerceIn(frame.top, maxOf(frame.top, frame.bottom - height))
    val left = button.left - frame.left - gap
    val right = frame.right - button.right - gap
    if (maxOf(left, right) >= width) {
        return Point(clampX(if (right >= left) button.right + gap else button.left - gap - width),
            clampY(button.centerY() - height / 2))
    }
    val above = button.top - frame.top
    val below = frame.bottom - button.bottom
    return Point(clampX(button.centerX() - width / 2),
        clampY(if (below >= above) button.bottom + gap else button.top - height - gap))
}
