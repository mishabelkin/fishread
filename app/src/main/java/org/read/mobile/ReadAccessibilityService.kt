package org.read.mobile

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.net.URI
import java.util.Locale
import kotlin.math.abs

private val ACCESSIBILITY_REACTION_LABEL_REGEX =
    Regex("""^(?:like|comment|reply|restack|repost|share|save)(?:\s*\(\d+\)|\s+\d+)?$""")
private val ACCESSIBILITY_REACTION_COUNT_REGEX =
    Regex("""^\d+\s+(?:like|likes|comment|comments|reply|replies|restack|restacks|repost|reposts)\b""")
private val ACCESSIBILITY_SHORT_COUNT_LABEL_REGEX =
    Regex("""^(?:\d+\s*)?(?:min read|minute read|read time)$""")
private val ACCESSIBILITY_ECONOMIST_TERMINAL_BOX_REGEX =
    Regex("""[\u25A0\u25AA\u25AC\u25AE\u25FC\u25FE\u2588]""")

internal fun shouldResumeExistingReaderSession(state: PlaybackUiState): Boolean {
    val documentId = state.currentDocumentId?.trim().orEmpty()
    if (!state.hasSegments || documentId.isBlank()) {
        return false
    }

    return state.isSpeaking
}

internal fun looksLikePdfSessionDocumentId(documentId: String): Boolean {
    val lower = documentId.trim().lowercase(Locale.US)
    return lower.startsWith("content://") ||
        lower.startsWith("file://") ||
        lower.endsWith(".pdf") ||
        lower.contains("/pdf/")
}

internal fun looksLikeBrowserOpenableUrl(url: String): Boolean {
    val normalized = url.trim()
    if (normalized.isBlank()) {
        return false
    }
    val lower = normalized.lowercase(Locale.US)
    return lower.startsWith("http://") || lower.startsWith("https://")
}

internal fun looksLikeBrowserPackage(packageName: String): Boolean {
    val lower = packageName.trim().lowercase(Locale.US)
    if (lower.isBlank()) {
        return false
    }

    // Match whole package segments: substring matching made "knowledge" an
    // Edge browser and "cooperative" an Opera browser.
    return lower.split('.').any { segment ->
        segment in BROWSER_PACKAGE_SEGMENTS ||
            segment.contains("browser") ||
            segment.startsWith("chrome") ||
            segment.startsWith("firefox")
    }
}

private fun isBrowserWidgetContainer(node: AccessibilityNodeInfo): Boolean {
    val id = node.viewIdResourceName?.substringAfterLast('/')
    val marked = (id != null && (marksArticleWidget(id) || marksAuthorProfile(id))) ||
        node.className?.toString().equals("figcaption", true) ||
        node.extras.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString().equals("figcaption", true)
    return marked && looksLikeBrowserPackage(node.packageName?.toString().orEmpty())
}

private val BROWSER_PACKAGE_SEGMENTS = setOf(
    "chrome", "chromium", "firefox", "fenix", "brave", "opera", "duckduckgo",
    "emmx", "edge", "vivaldi", "kiwi", "sbrowser"
)

internal data class TrackedBrowserUrl(
    val packageName: String,
    val url: String,
    val capturedAtMs: Long,
    val pageSignature: String
)

internal data class AccessibilityNodeTextCandidate(
    val text: String,
    val fromContentDescription: Boolean
)

internal fun resolveRecentTrackedBrowserUrl(
    activePackageName: String,
    trackedBrowserUrl: TrackedBrowserUrl?,
    nowMs: Long,
    maxAgeMs: Long,
    currentPageSignature: String?
): String? {
    val normalizedActivePackage = activePackageName.trim().lowercase(Locale.US)
    if (!looksLikeBrowserPackage(normalizedActivePackage)) {
        return null
    }

    val tracked = trackedBrowserUrl ?: return null
    if (tracked.packageName != normalizedActivePackage) {
        return null
    }
    if (!looksLikeBrowserOpenableUrl(tracked.url)) {
        return null
    }
    if (nowMs - tracked.capturedAtMs > maxAgeMs) {
        return null
    }
    val normalizedCurrentSignature = currentPageSignature
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    if (tracked.pageSignature != normalizedCurrentSignature) {
        return null
    }

    return tracked.url
}

private val BROWSER_RENDERED_CAPTURE_HOST_SUFFIXES = listOf(
    "wsj.com",
    "nytimes.com"
)

internal fun shouldPreferBrowserRenderedCaptureForUrl(url: String): Boolean {
    if (!looksLikeBrowserOpenableUrl(url) || looksLikePdfSessionDocumentId(url)) {
        return false
    }

    val host = runCatching {
        java.net.URI(url).host.orEmpty().lowercase(Locale.US)
    }.getOrDefault("")
    if (host.isBlank()) {
        return false
    }

    return BROWSER_RENDERED_CAPTURE_HOST_SUFFIXES.any { suffix ->
        host == suffix || host.endsWith(".$suffix")
    }
}

// A substantial rendered capture is preferred for any site: re-downloading a page
// the browser is already showing costs 1-4s on ordinary articles and 10-40s on
// bot-protected ones. Tuned hosts (WSJ/NYT) keep their lower threshold; other
// sites need a clearly article-sized capture before skipping the network fetch.
private const val GENERAL_RENDERED_CAPTURE_MIN_BLOCKS = 6
private const val GENERAL_RENDERED_CAPTURE_MIN_CHARS = 1_500

internal fun shouldPreferCapturedBrowserPage(
    activePackageName: String,
    currentUrl: String,
    combinedBlockCount: Int,
    combinedChars: Int
): Boolean {
    if (!looksLikeBrowserPackage(activePackageName)) {
        return false
    }
    if (!looksLikeBrowserOpenableUrl(currentUrl) || looksLikePdfSessionDocumentId(currentUrl)) {
        return false
    }

    if (isSubstackPostUrl(currentUrl)) return false

    if (shouldPreferBrowserRenderedCaptureForUrl(currentUrl)) {
        return combinedBlockCount >= 2 && combinedChars >= 240
    }

    return combinedBlockCount >= GENERAL_RENDERED_CAPTURE_MIN_BLOCKS &&
        combinedChars >= GENERAL_RENDERED_CAPTURE_MIN_CHARS
}

internal fun shouldAttemptAccessibilityAutoScroll(
    activePackageName: String,
    hasScrollTarget: Boolean,
    combinedBlockCount: Int,
    combinedChars: Int,
    alreadyExposedEnough: Boolean
): Boolean {
    if (!hasScrollTarget) {
        return false
    }

    val packageName = activePackageName.trim().lowercase(Locale.US)
    if (packageName.contains("launcher") || packageName.contains("systemui")) {
        return false
    }

    // Content sufficiency comes FIRST: a harvest that already holds an
    // article's worth of body text never needs scrolling. The exposure-shape
    // heuristic below is unreliable on Chrome (offscreen web nodes are often
    // reported visible), and letting it force scrolling ignored captures with
    // dozens of paragraphs already in hand.
    val richHarvest = combinedChars >= 6_000 ||
        (combinedBlockCount >= 12 && combinedChars >= 3_500)
    if (richHarvest) {
        return false
    }

    if (!alreadyExposedEnough) {
        return true
    }

    return looksLikeBrowserPackage(packageName)
}

internal fun shouldUseExposedAccessibilityBlocks(
    activePackageName: String,
    sourceLabel: String?
): Boolean {
    // Browsers expose far more of the document in the accessibility tree than is
    // visible on screen — often the entire loaded article. The old carve-out that
    // captured visible-only text on WSJ/NYT produced first-screen stubs whenever
    // auto-scroll found no scroll target; the chrome trimming is now strong enough
    // to clean the full exposed tree on those sites too.
    return true
}


internal fun shouldReusePlaybackForCapture(
    mode: CaptureMode,
    state: PlaybackUiState,
    currentUrl: String?
): Boolean {
    val currentDocumentId = state.currentDocumentId?.trim().orEmpty()
    if (!state.hasSegments || currentDocumentId.isBlank()) {
        return false
    }
    // An old screen-only copy of this very post may be the one being repaired.
    if (!state.isSpeaking && currentUrl != null && isSubstackPostUrl(currentUrl)) return false
    return when (mode) {
        CaptureMode.PLAY_LATER -> false
        // The explicit action targets the visible page. If identity is uncertain
        // (including a different hash route), capture rather than resume.
        CaptureMode.PLAY_NOW -> currentUrl?.trim() == currentDocumentId
        CaptureMode.OPEN -> shouldResumeExistingReaderSession(state) ||
            (!currentUrl.isNullOrBlank() &&
                normalizeBrowserDocumentIdentity(currentDocumentId) == normalizeBrowserDocumentIdentity(currentUrl))
    }
}

internal fun normalizeBrowserDocumentIdentity(documentId: String): String {
    val normalized = documentId.trim()
    val fragmentStripped = normalized.substringBefore('#').trim()
    return runCatching {
        val uri = android.net.Uri.parse(fragmentStripped)
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        if ((scheme == "http" || scheme == "https") && host.isNotBlank()) {
            buildString {
                append(scheme)
                append("://")
                append(host)
                val port = uri.port
                if (port >= 0 && port != (if (scheme == "https") 443 else 80)) append(':').append(port)
                val path = uri.encodedPath.orEmpty().trimEnd('/')
                if (path.isNotBlank()) {
                    append(path)
                }
                uri.encodedQuery?.takeIf { it.isNotBlank() }?.let {
                    append('?')
                    append(it)
                }
            }
        } else {
            fragmentStripped.trimEnd('/').lowercase(Locale.US)
        }
    }.getOrElse {
        fragmentStripped.trimEnd('/').lowercase(Locale.US)
    }
}


internal data class AccessibilityUrlCandidate(
    val url: String,
    val score: Int
)

internal fun normalizeAccessibilityUrlCandidate(text: String): List<String> {
    val normalized = text
        .replace('\u00A0', ' ')
        .trim()
    if (normalized.isBlank()) {
        return emptyList()
    }

    val fullUrlMatches = Regex("""https?://[^\s<>"'()]+""", RegexOption.IGNORE_CASE)
        .findAll(normalized)
        .map { sanitizeAccessibilityUrl(it.value) }
        .filter { looksLikeBrowserOpenableUrl(it) }
        .toList()
    if (fullUrlMatches.isNotEmpty()) {
        return fullUrlMatches
    }

    val bareUrlMatches = Regex(
        """\b(?:[a-z0-9-]+\.)+[a-z]{2,}(?:/[^\s<>"']*)?""",
        RegexOption.IGNORE_CASE
    ).findAll(normalized)
        .map { "https://${sanitizeAccessibilityUrl(it.value)}" }
        .filter { looksLikeBrowserOpenableUrl(it) }
        .toList()

    return bareUrlMatches
}

internal fun chooseBestAccessibilityUrlCandidate(candidates: List<AccessibilityUrlCandidate>): String? {
    return candidates
        .filter { looksLikeBrowserOpenableUrl(it.url) }
        .maxWithOrNull(
            compareBy<AccessibilityUrlCandidate> { it.score }
                .thenBy { it.url.length }
        )
        ?.url
}


internal fun resolveAccessibilityNodeTextCandidate(
    rawText: String?,
    rawContentDescription: String?,
    isLink: Boolean = false
): AccessibilityNodeTextCandidate? {
    val normalizedText = withoutWindowHint(normalizeAccessibilityNodeText(rawText), isLink)
    if (normalizedText.isNotBlank()) {
        return AccessibilityNodeTextCandidate(
            text = normalizedText,
            fromContentDescription = false
        )
    }

    val normalizedContentDescription = withoutWindowHint(normalizeAccessibilityNodeText(rawContentDescription), isLink)
    if (!shouldUseAccessibilityContentDescriptionFallback(normalizedContentDescription)) {
        return null
    }

    return AccessibilityNodeTextCandidate(
        text = normalizedContentDescription,
        fromContentDescription = true
    )
}

private fun normalizeAccessibilityNodeText(raw: String?): String {
    return raw
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        .orEmpty()
}

internal fun shouldUseAccessibilityContentDescriptionFallback(text: String): Boolean {
    if (text.isBlank()) {
        return false
    }

    val normalized = text.replace(Regex("\\s+"), " ").trim()
    val lower = normalized.lowercase(Locale.US)
    if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) {
        return false
    }
    if (lower.contains("%2f") || lower.contains("%3a")) {
        return false
    }

    val punctuationCount = normalized.count { !it.isLetterOrDigit() && !it.isWhitespace() }
    return punctuationCount <= maxOf(4, normalized.length / 3)
}

internal fun normalizeBrowserPageSignature(text: String?): String? {
    val normalized = text
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        .orEmpty()
    if (normalized.length !in 4..220) {
        return null
    }

    val lower = normalized.lowercase(Locale.US)
    if (
        lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("www.") ||
        lower in setOf("subscribe", "sign in", "search", "menu", "home", "back")
    ) {
        return null
    }

    return normalizeAccessibilityToken(normalized)
        .replace(Regex("\\s+"), " ")
        .takeIf { it.length >= 4 }
}

private fun sanitizeAccessibilityUrl(url: String): String {
    return url.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
}

// Every plain getChild() is a binder round-trip; on a long article the tree has
// thousands of nodes, so full walks cost seconds. Hybrid descendant prefetch
// (API 33+) batches whole subtrees into single IPC calls — but ONLY near the
// traversal root: requesting it at every level re-prefetches overlapping
// subtrees (O(n * depth) work, measured at multi-second walks on deep pages).
// Deeper levels are served by the accessibility cache the prefetch populated.
private const val PREFETCH_MAX_DEPTH = 1

private fun AccessibilityNodeInfo.childWithPrefetch(index: Int, depth: Int = 0): AccessibilityNodeInfo? {
    return if (depth <= PREFETCH_MAX_DEPTH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getChild(index, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID)
    } else {
        getChild(index)
    }
}

class ReadAccessibilityService : AccessibilityService() {
    companion object {
        private const val LOG_TAG = "ReadAccessibility"
        // WSJ-style pages virtualize: text only enters the accessibility tree as
        // it renders, and rendering lags each scroll. The step cap governs only
        // worst-case length — reaching the page bottom (scroll action returns
        // false) still ends the capture immediately. When the tree already looked
        // fully exposed at tap time (NYT), scrolling is only a completeness
        // double-check, so the stall exit is fast; pages that showed signs of
        // virtualization get the patient budget.
        private const val MAX_AUTO_SCROLL_STEPS = 36
        // Stall limits count QUIET COLLECTS (collection passes that add nothing).
        private const val PATIENT_STALLED_SCROLL_STEPS = 2
        private const val FAST_STALLED_SCROLL_STEPS = 1
        private const val SCROLL_SETTLE_DELAY_MS = 650L
        private const val NEXT_SCROLL_DELAY_MS = 60L
        private const val CANCEL_WINDOW_MS = 1_100L
        private const val THIN_CAPTURE_RETRY_DELAY_MS = 1_200L

        // Rendered nodes persist in the tree, so scrolling two viewports before
        // each settle halves the waits, and the expensive collection pass (a full
        // walk of the accumulated tree) only needs to run every few cycles for
        // growth/footer detection — the final collect sweeps everything anyway.
        private const val SCROLL_REPEAT_GAP_MS = 140L
        private const val COLLECT_EVERY_CYCLES = 3
        private const val INTERMEDIATE_SETTLE_DELAY_MS = 250L
        private const val PAGE_SIGNATURE_MAX_NODES = 600
        // Address-bar view ids of common browsers (prefixed with the package).
        private val BROWSER_URL_BAR_VIEW_ID_SUFFIXES = listOf(
            "url_bar",
            "mozac_browser_toolbar_url_view",
            "location_bar_edit_text",
            "url_field",
            "omnibarTextInput"
        )
        private const val BROWSER_URL_TRACK_MAX_AGE_MS = 60_000L
        private const val BROWSER_URL_TRACK_THROTTLE_MS = 1_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // Only collection callbacks go here: cancellation must not clear playback menu events.
    private val captureHandler = Handler(Looper.getMainLooper())
    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null
    private val playbackMenu by lazy {
        AccessibilityPlaybackMenu(
            context = this,
            handler = mainHandler,
            onPlayNow = { captureActiveWindowIntoRead(CaptureMode.PLAY_NOW) },
            onPlayLater = { captureActiveWindowIntoRead(CaptureMode.PLAY_LATER) },
            onSwitchToApp = ::bringReaderTaskToFront
        )
    }
    private var captureMode = CaptureMode.OPEN
    private var activeCaptureSession: AccessibilityCaptureSession? = null
    private var lastTrackedBrowserUrl: TrackedBrowserUrl? = null
    private var lastBrowserUrlTrackAttemptAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            eventTypes =
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            notificationTimeout = 0
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        registerAccessibilityButtonCallbackIfSupported()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        maybeTrackBrowserUrl(event)
    }

    override fun onInterrupt() = cancelCapture()

    override fun onDestroy() {
        unregisterAccessibilityButtonCallbackIfSupported()
        playbackMenu.dismiss()
        cancelCapture()
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterAccessibilityButtonCallbackIfSupported()
        playbackMenu.dismiss()
        cancelCapture()
        return super.onUnbind(intent)
    }

    internal fun captureActiveWindowIntoRead(
        mode: CaptureMode = CaptureMode.OPEN,
        root: AccessibilityNodeInfo? = rootInActiveWindow
    ) {
        if (activeCaptureSession != null) {
            showToast(getString(R.string.accessibility_capture_in_progress))
            return
        }
        captureMode = mode

        if (root?.packageName?.toString() == packageName) {
            startActivity(ReaderAccessibilityIntents.createBackgroundReaderIntent(this))
            return
        }

        val playbackState = ReaderPlaybackStore.uiState.value
        if (root == null) {
            if (shouldReusePlaybackForCapture(mode, playbackState, currentUrl = null)) {
                deliverCaptureResult(ReaderAccessibilityIntents.createOpenReaderIntent(this))
                return
            }
            showToast(getString(R.string.accessibility_capture_no_text))
            return
        }

        val activePackageName = root.packageName?.toString().orEmpty()
        val activePageSignature = findBrowserPageSignature(root)
        val currentUrl = (findBrowserUrlByViewId(root) ?: findBrowserCurrentUrl(root))?.also { resolvedUrl ->
            rememberTrackedBrowserUrl(activePackageName, resolvedUrl, activePageSignature)
        } ?: resolveRecentTrackedBrowserUrl(
            activePackageName = activePackageName,
            trackedBrowserUrl = lastTrackedBrowserUrl,
            nowMs = SystemClock.elapsedRealtime(),
            maxAgeMs = BROWSER_URL_TRACK_MAX_AGE_MS,
            currentPageSignature = activePageSignature
        )

        if (shouldReusePlaybackForCapture(mode, playbackState, currentUrl)) {
            deliverCaptureResult(ReaderAccessibilityIntents.createOpenReaderIntent(this))
            return
        }

        if (currentUrl != null) {
            val session = AccessibilityCaptureSession(sourceLabel = currentUrl, packageName = activePackageName)
            val windowSummary = collectCurrentWindowBlocks(session, root)
            val initialScrollTarget = findBestScrollableNode(root)
            val shouldCaptureRenderedBrowserText = shouldPreferCapturedBrowserPage(
                activePackageName = activePackageName,
                currentUrl = currentUrl,
                combinedBlockCount = windowSummary.combinedBlockCount,
                combinedChars = windowSummary.combinedChars
            )

            if (!shouldCaptureRenderedBrowserText) {
                val browserFallbackCapture = buildImmediateBrowserFallbackCapture(
                    root = root,
                    currentUrl = currentUrl,
                    sessionBlocks = session.blocks
                )
                Log.i(
                    LOG_TAG,
                    "Opening browser URL with fallback backup for $currentUrl; backupChars=${browserFallbackCapture?.text?.length ?: 0}"
                )
                initialScrollTarget?.recycle()
                completeCapture(session,
                    ReaderAccessibilityIntents.createOpenUrlIntent(
                        context = this,
                        url = currentUrl,
                        fallbackCapture = browserFallbackCapture?.withCapturedLinks(session.linkEvidence)
                    )
                )
                return
            }

            if (windowSummary.newBlockCount == 0 && initialScrollTarget == null) {
                val browserFallbackCapture = buildImmediateBrowserFallbackCapture(
                    root = root,
                    currentUrl = currentUrl,
                    sessionBlocks = session.blocks
                )
                Log.i(
                    LOG_TAG,
                    "Opening browser URL without scroll target for $currentUrl; backupChars=${browserFallbackCapture?.text?.length ?: 0}"
                )
                completeCapture(session,
                    ReaderAccessibilityIntents.createOpenUrlIntent(
                        context = this,
                        url = currentUrl,
                        fallbackCapture = browserFallbackCapture?.withCapturedLinks(session.linkEvidence)
                    )
                )
                return
            }

            val (cleanBodyBlocks, cleanBodyChars) = cleanedCaptureBodyStats(session)
            val shouldAutoScroll = shouldAttemptAccessibilityAutoScroll(
                activePackageName = activePackageName,
                hasScrollTarget = initialScrollTarget != null,
                combinedBlockCount = cleanBodyBlocks,
                combinedChars = cleanBodyChars,
                alreadyExposedEnough = windowSummary.alreadyExposedEnough
            )
            Log.i(
                LOG_TAG,
                "Auto-scroll decision for $currentUrl: bodyBlocks=$cleanBodyBlocks, bodyChars=$cleanBodyChars, " +
                    "rawBlocks=${session.blocks.size}, exposedEnough=${windowSummary.alreadyExposedEnough}, scroll=$shouldAutoScroll"
            )
            initialScrollTarget?.recycle()
            if (shouldAutoScroll) {
                session.fullyExposedAtStart = windowSummary.alreadyExposedEnough
                beginCapture(session)
                scheduleNextAutoScrollStep()
            } else {
                finishCapture(session)
            }
            return
        }

        val session = AccessibilityCaptureSession(packageName = activePackageName)
        val windowSummary = collectCurrentWindowBlocks(session, root)
        val initialScrollTarget = findBestScrollableNode(root)
        if (windowSummary.newBlockCount == 0 && initialScrollTarget == null) {
            showToast(getString(R.string.accessibility_capture_no_text))
            return
        }

        val (cleanBodyBlocks, cleanBodyChars) = cleanedCaptureBodyStats(session)
        val shouldAutoScroll = shouldAttemptAccessibilityAutoScroll(
            activePackageName = activePackageName,
            hasScrollTarget = initialScrollTarget != null,
            combinedBlockCount = cleanBodyBlocks,
            combinedChars = cleanBodyChars,
            alreadyExposedEnough = windowSummary.alreadyExposedEnough
        )
        Log.i(
            LOG_TAG,
            "Auto-scroll decision (no url): bodyBlocks=$cleanBodyBlocks, bodyChars=$cleanBodyChars, " +
                "rawBlocks=${session.blocks.size}, exposedEnough=${windowSummary.alreadyExposedEnough}, scroll=$shouldAutoScroll"
        )
        initialScrollTarget?.recycle()
        if (shouldAutoScroll) {
            session.fullyExposedAtStart = windowSummary.alreadyExposedEnough
            beginCapture(session)
            scheduleNextAutoScrollStep()
        } else {
            finishCapture(session)
        }
    }

    internal fun extractCapturedBlocks(
        root: AccessibilityNodeInfo,
        visibleOnly: Boolean = true,
        preserveSourceOrder: Boolean = false,
        links: MutableSet<LinkEvidence>? = null
    ): List<String> {
        val rawBlocks = mutableListOf<AccessibilityTextBlock>()
        collectCandidateBlocks(root, rawBlocks, visibleOnly, links = links)
        return mergeAccessibilityBlocks(rawBlocks, preserveSourceOrder = preserveSourceOrder)
    }

    private fun collectCurrentWindowBlocks(
        session: AccessibilityCaptureSession,
        root: AccessibilityNodeInfo,
        skipVisiblePass: Boolean = false,
        preferredContentRoot: AccessibilityNodeInfo? = null
    ): WindowCaptureSummary {
        val activePackageName = root.packageName?.toString().orEmpty()
        val browserSourceOrder = looksLikeBrowserPackage(activePackageName)
        // The session's cached scroll target saves a full-tree search per cycle;
        // it must not be recycled here (the session owns it).
        val cachedRoot = preferredContentRoot?.takeIf { it.refresh() }
        val contentRoot = cachedRoot ?: findBestScrollableNode(root)
        // Accessibility traversal involves cross-process calls. Collect once,
        // then derive both views from the same snapshot in memory.
        val rawBlocks = mutableListOf<AccessibilityTextBlock>()
        try {
            collectCandidateBlocks(contentRoot ?: root, rawBlocks, visibleOnly = false, links = session.linkEvidence)
        } finally {
            if (contentRoot !== cachedRoot) {
                contentRoot?.recycle()
            }
        }
        val visibleBlocks = if (skipVisiblePass) {
            emptyList()
        } else {
            mergeAccessibilityBlocks(rawBlocks.filter { it.isVisibleToUser }, browserSourceOrder)
        }
        val exposedBlocks = if (shouldUseExposedAccessibilityBlocks(activePackageName, session.sourceLabel)) {
            mergeAccessibilityBlocks(rawBlocks, browserSourceOrder)
        } else {
            emptyList()
        }

        val combinedBlocks = chooseAccessibilitySnapshotBlocks(visibleBlocks, exposedBlocks)
        val combinedChars = combinedBlocks.sumOf { it.length }

        val newBlocks = combinedBlocks.filter { block ->
            val token = normalizeAccessibilityToken(block)
            token.isNotBlank() && session.seenTokens.add(token)
        }
        if (browserSourceOrder) {
            session.blocks = mergeBrowserSnapshots(session.blocks, combinedBlocks)
        } else {
            session.blocks = session.blocks + newBlocks
        }
        return WindowCaptureSummary(
            newBlockCount = newBlocks.size,
            sawTerminalFooter = newBlocks.takeLast(8).any(::looksLikeCaptureTerminalFooter),
            combinedBlockCount = combinedBlocks.size,
            combinedChars = combinedChars,
            alreadyExposedEnough = isLikelyAlreadyFullyExposed(visibleBlocks, exposedBlocks)
        )
    }

    private fun beginCapture(session: AccessibilityCaptureSession) {
        if (activeCaptureSession === session) return
        activeCaptureSession = session
        showCollectingOverlay()
        session.allowDeliveryAt = SystemClock.uptimeMillis() + CANCEL_WINDOW_MS
    }

    private fun cancelCapture() {
        captureHandler.removeCallbacksAndMessages(null)
        activeCaptureSession?.scrollTargetNode?.recycle()
        activeCaptureSession = null
        captureMode = CaptureMode.OPEN
        hideCollectingOverlay()
    }

    private fun completeCapture(session: AccessibilityCaptureSession, intent: Intent) {
        // Even a single-screen capture needs a chance to cancel before opening or saving.
        beginCapture(session)
        val deliver = Runnable {
            if (activeCaptureSession !== session) return@Runnable
            activeCaptureSession = null
            hideCollectingOverlay()
            deliverCaptureResult(intent)
        }
        if (session.allowDeliveryAt > SystemClock.uptimeMillis()) {
            captureHandler.postAtTime(deliver, session.allowDeliveryAt)
        } else {
            deliver.run()
        }
    }

    // Accessibility services may add TYPE_ACCESSIBILITY_OVERLAY windows without
    // the system-alert permission; the pill stays up for the whole collection
    // instead of a toast that fades after a few seconds.
    private var collectingOverlayView: View? = null

    private fun showCollectingOverlay() {
        if (collectingOverlayView != null) {
            return
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val pill = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(4), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(0xF220272B.toInt())
            }
            addView(TextView(context).apply {
                text = getString(R.string.accessibility_capture_collecting)
                setTextColor(AndroidColor.WHITE)
                textSize = 14f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.action_cancel)
                isAllCaps = false
                setTextColor(0xFF9FE8DE.toInt())
                minHeight = dp(48)
                setOnClickListener { cancelCapture() }
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(56)
        }
        runCatching {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(pill, params)
            collectingOverlayView = pill
        }
    }

    private fun hideCollectingOverlay() {
        collectingOverlayView?.let { view ->
            runCatching {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
            }
        }
        collectingOverlayView = null
    }

    private fun scheduleNextAutoScrollStep() {
        captureHandler.postDelayed(
            { runAutoScrollStep() },
            NEXT_SCROLL_DELAY_MS
        )
    }

    private fun looksLikeCaptureTerminalFooter(text: String): Boolean {
        val lower = text.lowercase(Locale.US)
        // End-of-document signatures only. The Celtra market-data widget is NOT
        // one: WSJ renders it mid-article, so stopping on it truncated captures.
        return (lower.contains("copyright") && lower.contains("all rights reserved")) ||
            lower.startsWith("a version of this article appears in print")
    }

    // The raw harvest includes chrome and recirculation, which can inflate counts
    // past the "enough content" floor while the article body is still partial.
    // Count body-shaped blocks (paragraph-length, sentence-ending) directly:
    // running the full trimmer here was wrong — its terminal stops could gut the
    // stats on complete pages and force pointless scrolling everywhere.
    private fun cleanedCaptureBodyStats(session: AccessibilityCaptureSession): Pair<Int, Int> {
        var bodyBlockCount = 0
        var bodyChars = 0
        session.blocks.forEach { raw ->
            val block = raw.trim()
            if (block.length < 100) {
                return@forEach
            }
            val last = block.lastOrNull()
            val endsLikeSentence =
                last == '.' || last == '!' || last == '?' || last == '”' || last == '"'
            // Link-heavy pages (NYT) split paragraphs into fragments without
            // terminal punctuation; long fragments are still body text.
            if (endsLikeSentence || block.length >= 180) {
                bodyBlockCount++
                bodyChars += block.length
            }
        }
        return bodyBlockCount to bodyChars
    }

    private fun stalledScrollLimitFor(session: AccessibilityCaptureSession): Int {
        return if (session.fullyExposedAtStart) {
            FAST_STALLED_SCROLL_STEPS
        } else {
            PATIENT_STALLED_SCROLL_STEPS
        }
    }

    private fun runAutoScrollStep() {
        val session = activeCaptureSession ?: return
        if (session.scrollStepCount >= MAX_AUTO_SCROLL_STEPS || session.stalledScrollCount >= stalledScrollLimitFor(session)) {
            finishCapture(session)
            return
        }

        if (!performForwardScroll(session)) {
            finishCapture(session)
            return
        }
        session.scrollStepCount += 1

        // Second viewport before the settle: rendered nodes persist in the tree,
        // so one collection sweeps both and the 650ms settle is paid once.
        captureHandler.postDelayed(
            {
                if (activeCaptureSession !== session) {
                    return@postDelayed
                }
                val reachedBottom = !performForwardScroll(session)
                session.cyclesSinceCollect += 1
                // Collect only when needed: at the bottom, on the cadence, or on
                // fully-exposed pages where the whole capture is a quick check.
                val shouldCollect = reachedBottom ||
                    session.fullyExposedAtStart ||
                    session.cyclesSinceCollect >= COLLECT_EVERY_CYCLES
                if (shouldCollect) {
                    settleAndCollect(session, reachedBottom)
                } else {
                    captureHandler.postDelayed(
                        { scheduleNextAutoScrollStep() },
                        INTERMEDIATE_SETTLE_DELAY_MS
                    )
                }
            },
            SCROLL_REPEAT_GAP_MS
        )
    }

    private fun sessionRootInActiveWindow(session: AccessibilityCaptureSession): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val expectedPackage = session.packageName ?: return root
        return root.takeIf { it.packageName?.toString() == expectedPackage }
    }

    private fun performForwardScroll(session: AccessibilityCaptureSession): Boolean {
        session.scrollTargetNode?.let { cached ->
            if (cached.refresh() && cached.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                return true
            }
            cached.recycle()
            session.scrollTargetNode = null
        }
        val root = sessionRootInActiveWindow(session) ?: return false
        val scrollTarget = findBestScrollableNode(root) ?: return false
        session.scrollTargetNode = scrollTarget
        return scrollTarget.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    private fun settleAndCollect(session: AccessibilityCaptureSession, reachedBottom: Boolean) {
        captureHandler.postDelayed(
            {
                if (activeCaptureSession !== session) {
                    return@postDelayed
                }
                val refreshedRoot = sessionRootInActiveWindow(session)
                if (refreshedRoot == null) {
                    // The window is gone or another app is in front: finish
                    // with what was collected from the original page.
                    finishCapture(session)
                    return@postDelayed
                }

                val collectStartMs = SystemClock.elapsedRealtime()
                val added = collectCurrentWindowBlocks(
                    session,
                    refreshedRoot,
                    skipVisiblePass = true,
                    preferredContentRoot = session.scrollTargetNode
                )
                Log.i(
                    LOG_TAG,
                    "Capture collect at step ${session.scrollStepCount}: +${added.newBlockCount} blocks " +
                        "(${session.blocks.size} total) in ${SystemClock.elapsedRealtime() - collectStartMs}ms"
                )
                session.cyclesSinceCollect = 0
                if (added.newBlockCount == 0) {
                    session.stalledScrollCount += 1
                } else {
                    session.stalledScrollCount = 0
                }

                // The copyright/print-edition footer is the end of readable
                // content: stop now instead of scrolling recirculation and
                // paying the stall tail.
                if (
                    reachedBottom ||
                    added.sawTerminalFooter ||
                    session.scrollStepCount >= MAX_AUTO_SCROLL_STEPS ||
                    session.stalledScrollCount >= stalledScrollLimitFor(session)
                ) {
                    finishCapture(session)
                } else {
                    scheduleNextAutoScrollStep()
                }
            },
            SCROLL_SETTLE_DELAY_MS
        )
    }

    private fun finishCapture(session: AccessibilityCaptureSession) {
        session.scrollTargetNode?.recycle()
        session.scrollTargetNode = null
        val browserUrl = session.sourceLabel?.takeIf(::looksLikeBrowserOpenableUrl)
        val openBlocks = if (browserUrl != null || looksLikeBrowserPackage(session.packageName.orEmpty())) {
            trimBrowserFallbackBlocks(
                session.blocks
                    .filter { it.isNotBlank() }
                    .distinctBy(::normalizeAccessibilityToken),
                    sourceLabel = session.sourceLabel
            )
        } else {
            session.blocks
        }
        val capturedText = openBlocks.joinToString("\n\n").trim()
        // A thin browser capture means the page never scrolled into the a11y tree
        // (Chrome often exposes no usable scroll target): first-screen text only —
        // title, credit, byline, lede. Opening that as the article silently
        // truncates it; route through the network fetch instead and keep the thin
        // capture only as the fallback.
        if (capturedText.length < 120 || isThinBrowserCapture(browserUrl, openBlocks, capturedText)) {
            // Thin often just means the tap landed before the page finished
            // hydrating; one delayed re-collect usually finds the full tree.
            if (!session.thinRetryDone && browserUrl != null) {
                session.thinRetryDone = true
                beginCapture(session)
                captureHandler.postDelayed(
                    {
                        if (activeCaptureSession !== session) {
                            return@postDelayed
                        }
                        sessionRootInActiveWindow(session)?.let { refreshedRoot ->
                            collectCurrentWindowBlocks(session, refreshedRoot)
                        }
                        finishCapture(session)
                    },
                    THIN_CAPTURE_RETRY_DELAY_MS
                )
                return
            }
            browserUrl?.let { fallbackUrl ->
                // Attach the capture even when thin: substantive-ness decides
                // whether it is PREFERRED over the fetch, but a thin snapshot as
                // the failure fallback still beats an empty error screen when the
                // fetch hits a paywall.
                val fallbackCapture = buildBrowserFallbackCaptureFromBlocks(
                    currentUrl = fallbackUrl,
                    blocks = openBlocks,
                    requireSubstantive = false
                )
                Log.i(
                    LOG_TAG,
                    "Capture too thin for $fallbackUrl (${capturedText.length} chars); opening URL with capture backup"
                )
                completeCapture(session,
                    ReaderAccessibilityIntents.createOpenUrlIntent(
                        context = this,
                        url = fallbackUrl,
                        fallbackCapture = fallbackCapture?.withCapturedLinks(session.linkEvidence)
                    )
                )
                return
            }
            if (capturedText.length < 120) {
                cancelCapture()
                showToast(getString(R.string.accessibility_capture_no_text))
                return
            }
        }

        val title = openBlocks.firstOrNull()?.takeIf(::looksLikeCapturedTitle)
        completeCapture(session,
            ReaderAccessibilityIntents.createOpenCapturedTextIntent(
                context = this,
                text = capturedText,
                links = resolveReaderLinks(capturedText, session.linkEvidence),
                title = title,
                sourceLabel = session.sourceLabel
            )
        )
    }

    // Every capture ends here. Open (the plain tap inside Read!) and "Play now"
    // hand the page to Read!; "Play later" saves it to "To read" in the
    // background so the user stays in the browser.
    private fun deliverCaptureResult(intent: Intent) {
        val mode = captureMode
        captureMode = CaptureMode.OPEN
        if (mode != CaptureMode.PLAY_LATER) {
            if (mode == CaptureMode.PLAY_NOW) {
                intent.putExtra(ReaderAccessibilityIntents.EXTRA_AUTO_PLAY, true)
            }
            startActivity(intent)
            return
        }
        val onSaved: (ReaderDocument?) -> Unit = { document ->
            showToast(
                if (document != null) {
                    getString(R.string.accessibility_saved_for_later, document.title)
                } else {
                    getString(R.string.accessibility_save_for_later_failed)
                }
            )
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val url = intent.dataString
                if (url.isNullOrBlank()) {
                    onSaved(null)
                    return
                }
                val fallbackCapture = normalizeBrowserOpenFallbackCapture(
                    text = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_URL_FALLBACK_CAPTURED_TEXT),
                    title = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_URL_FALLBACK_CAPTURED_TITLE),
                    sourceLabel = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_URL_FALLBACK_CAPTURED_SOURCE),
                    url = url,
                    links = ReaderAccessibilityIntents.readLinks(intent, intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_URL_FALLBACK_CAPTURED_TEXT))
                )
                showToast(getString(R.string.accessibility_saving_for_later))
                ReaderSaveForLater.saveUrl(this, url, fallbackCapture, onSaved)
            }
            ReaderAccessibilityIntents.ACTION_OPEN_CAPTURED_TEXT -> {
                val text = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_CAPTURED_TEXT)?.trim()
                if (text.isNullOrBlank()) {
                    onSaved(null)
                    return
                }
                showToast(getString(R.string.accessibility_saving_for_later))
                ReaderSaveForLater.saveText(
                    context = this,
                    text = text,
                    title = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_CAPTURED_TITLE),
                    sourceLabel = intent.getStringExtra(ReaderAccessibilityIntents.EXTRA_CAPTURED_SOURCE),
                    links = ReaderAccessibilityIntents.readLinks(intent, text),
                    onDone = onSaved
                )
            }
            else -> onSaved(null)
        }
    }

    private fun buildImmediateBrowserFallbackCapture(
        root: AccessibilityNodeInfo,
        currentUrl: String,
        sessionBlocks: List<String> = emptyList()
    ): BrowserOpenFallbackCapture? {
        // We already walked the exposed tree. For a structured post use that
        // snapshot as the offline backup without walking the browser again.
        if (isSubstackPostUrl(currentUrl)) {
            buildBrowserFallbackCaptureFromBlocks(currentUrl, sessionBlocks)?.let { return it }
        }
        val contentRoot = findBestScrollableNode(root)
        val visibleBlocks = try {
            trimBrowserFallbackBlocks(
                extractCapturedBlocks(contentRoot ?: root, visibleOnly = true, preserveSourceOrder = true)
                    .distinctBy(::normalizeAccessibilityToken),
                    sourceLabel = currentUrl
            )
        } finally {
            contentRoot?.recycle()
        }
        val visibleCapture = normalizeBrowserOpenFallbackCapture(
            text = visibleBlocks.joinToString("\n\n").trim(),
            title = visibleBlocks.firstOrNull()?.takeIf(::looksLikeCapturedTitle),
            sourceLabel = currentUrl,
            url = currentUrl
        )

        val sessionSnapshotBlocks = trimBrowserFallbackBlocks(
            sessionBlocks
                .filter { it.isNotBlank() }
                .distinctBy(::normalizeAccessibilityToken),
                sourceLabel = currentUrl
        )
        val sessionCapture = buildBrowserFallbackCaptureFromBlocks(currentUrl, sessionSnapshotBlocks)

        return choosePreferredBrowserOpenFallbackCapture(
            visibleCapture = visibleCapture,
            sessionCapture = sessionCapture
        )
    }

    private fun buildBrowserFallbackCaptureFromBlocks(
        currentUrl: String,
        blocks: List<String>,
        requireSubstantive: Boolean = true
    ): BrowserOpenFallbackCapture? {
        val trimmedBlocks = trimBrowserFallbackBlocks(
            blocks
                .filter { it.isNotBlank() }
                .distinctBy(::normalizeAccessibilityToken),
                sourceLabel = currentUrl
        )
        return normalizeBrowserOpenFallbackCapture(
            text = trimmedBlocks.joinToString("\n\n").trim(),
            title = trimmedBlocks.firstOrNull()?.takeIf(::looksLikeCapturedTitle),
            sourceLabel = currentUrl,
            url = currentUrl
        )?.takeIf { !requireSubstantive || isSubstantiveBrowserOpenFallbackCapture(it) }
    }

    private fun findBrowserCurrentUrl(root: AccessibilityNodeInfo): String? {
        val candidates = mutableListOf<AccessibilityUrlCandidate>()

        fun visit(node: AccessibilityNodeInfo, depth: Int = 0) {
            val marker = buildString {
                append(node.viewIdResourceName.orEmpty())
                append(' ')
                append(node.className?.toString().orEmpty())
                append(' ')
                append(node.packageName?.toString().orEmpty())
            }.lowercase(Locale.US)

            val markerScore = when {
                marker.contains("url_bar") ||
                    marker.contains("address") ||
                    marker.contains("omnibox") ||
                    marker.contains("location_bar") ||
                    marker.contains("search_box") -> 6
                marker.contains("toolbar") -> 2
                else -> 0
            }
            val className = node.className?.toString().orEmpty().lowercase(Locale.US)
            val rawTexts = sequenceOf(
                node.text?.toString(),
                node.contentDescription?.toString()
            ).filterNotNull().toList()
            val looksLikeAddressBarField =
                markerScore >= 6 ||
                    (
                        markerScore >= 2 &&
                            (node.isFocused || node.isAccessibilityFocused)
                    ) ||
                    (
                        (className.contains("edittext") || className.contains("autocomplete")) &&
                            rawTexts.any { it.contains("http://", ignoreCase = true) || it.contains("https://", ignoreCase = true) }
                    )

            if (looksLikeAddressBarField) {
                rawTexts.forEach { rawText ->
                    normalizeAccessibilityUrlCandidate(rawText).forEach { url ->
                        candidates += AccessibilityUrlCandidate(
                            url = url,
                            // Parenthesised: without them Kotlin parsed the
                            // later bonuses into the first if's else branch.
                            score = markerScore +
                                (if (node.isVisibleToUser) 2 else 0) +
                                (if (node.isFocused || node.isAccessibilityFocused) 2 else 0) +
                                (if (rawText.contains("http://", ignoreCase = true) || rawText.contains("https://", ignoreCase = true)) 2 else 0)
                        )
                    }
                }
            }

            for (index in 0 until node.childCount) {
                node.childWithPrefetch(index, depth)?.let { child ->
                    try {
                        visit(child, depth + 1)
                    } finally {
                        child.recycle()
                    }
                }
            }
        }

        visit(root)
        return chooseBestAccessibilityUrlCandidate(candidates)
    }

    private fun findBrowserPageSignature(root: AccessibilityNodeInfo): String? {
        var bestScore = Int.MIN_VALUE
        var bestSignature: String? = null
        // The title sits near the top of the tree; Chrome reports off-screen
        // nodes as visible, so an unbounded walk visited the whole article.
        // Capture and background tracking share this bound, so their
        // signatures stay comparable.
        var visitedNodes = 0

        fun visit(node: AccessibilityNodeInfo, depth: Int = 0) {
            if (!node.isVisibleToUser || visitedNodes >= PAGE_SIGNATURE_MAX_NODES) {
                return
            }
            visitedNodes += 1

            val rawText = node.text?.toString()
            val signature = normalizeBrowserPageSignature(rawText)
            if (signature != null) {
                val className = node.className?.toString()?.lowercase(Locale.US).orEmpty()
                val isHeading = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading
                var score = signature.length.coerceAtMost(80)
                if (className.contains("webview")) {
                    score += 160
                }
                if (isHeading) {
                    score += 80
                }
                if (looksLikeCapturedTitle(rawText.orEmpty())) {
                    score += 40
                }
                if (score > bestScore) {
                    bestScore = score
                    bestSignature = signature
                }
            }

            for (index in 0 until node.childCount) {
                node.childWithPrefetch(index, depth)?.let { child ->
                    try {
                        visit(child, depth + 1)
                    } finally {
                        child.recycle()
                    }
                }
            }
        }

        visit(root)
        return bestSignature
    }

    private fun collectCandidateBlocks(
        node: AccessibilityNodeInfo,
        output: MutableList<AccessibilityTextBlock>,
        visibleOnly: Boolean,
        depth: Int = 0,
        ancestorsVisible: Boolean = true,
        coveredAncestorText: String? = null,
        coveredBlockIndex: Int? = null,
        links: MutableSet<LinkEvidence>? = null
    ) {
        if (node.isPassword || (visibleOnly && !node.isVisibleToUser) || isBrowserWidgetContainer(node)) {
            return
        }

        val rawText = node.text
        val targetUrl = node.extras.getCharSequence("AccessibilityNodeInfo.targetUrl")?.toString()
        val textCandidate = resolveAccessibilityNodeTextCandidate(
            rawText = rawText?.toString(),
            rawContentDescription = node.contentDescription?.toString(),
            isLink = targetUrl != null || node.isClickable
        )
        val normalizedCandidate = textCandidate?.text?.replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ")?.trim()
        val coveredByAncestor = !normalizedCandidate.isNullOrBlank() &&
            coveredAncestorText?.contains(normalizedCandidate) == true
        val included = textCandidate != null && !coveredByAncestor && shouldIncludeNodeText(node, textCandidate)
        if ((included || coveredByAncestor) && links != null && links.size < 1024 && textCandidate != null) {
            links.addAll(spannedLinkEvidence(rawText))
            if (targetUrl != null && safeReaderUrl(targetUrl)) {
                val label = textCandidate.text
                val pos = coveredAncestorText?.indexOf(label) ?: -1
                links += if (coveredAncestorText != null && pos >= 0 && pos == coveredAncestorText.lastIndexOf(label)) {
                    evidenceAt(coveredAncestorText, pos, pos + label.length, targetUrl)
                } else LinkEvidence(label, targetUrl)
            }
        }
        // A browser may echo a child's decorated label inside the complete parent paragraph.
        if (coveredByAncestor && coveredBlockIndex != null && textCandidate != null && (targetUrl != null || node.isClickable)) {
            val decorated = normalizeAccessibilityNodeText(if (textCandidate.fromContentDescription) {
                node.contentDescription?.toString()
            } else rawText?.toString())
            if (decorated != textCandidate.text) {
                val parent = output[coveredBlockIndex]
                output[coveredBlockIndex] = parent.copy(text = parent.text.replace(decorated, textCandidate.text))
            }
        }
        var descendantCoverage = coveredAncestorText
        var descendantBlockIndex = coveredBlockIndex
        if (included && textCandidate != null) {
            descendantBlockIndex = output.size
            val bounds = Rect().also(node::getBoundsInScreen)
            output += AccessibilityTextBlock(
                text = textCandidate.text,
                top = bounds.top,
                left = bounds.left,
                bottom = bounds.bottom,
                right = bounds.right,
                isHeading = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading,
                isClickable = node.isClickable,
                className = node.className?.toString().orEmpty(),
                packageName = node.packageName?.toString().orEmpty(),
                isVisibleToUser = ancestorsVisible && node.isVisibleToUser
            )
            descendantCoverage = normalizedCandidate
        }

        for (index in 0 until node.childCount) {
            node.childWithPrefetch(index, depth)?.let { child ->
                collectCandidateBlocks(child, output, visibleOnly, depth + 1,
                    ancestorsVisible && node.isVisibleToUser, descendantCoverage, descendantBlockIndex, links)
                child.recycle()
            }
        }
    }

    private fun shouldIncludeNodeText(
        node: AccessibilityNodeInfo,
        candidate: AccessibilityNodeTextCandidate
    ): Boolean {
        if (candidate.text.isBlank() || node.isPassword) {
            return false
        }

        val packageName = node.packageName?.toString().orEmpty().lowercase(Locale.US)
        if (packageName.contains("systemui")) {
            return false
        }

        val normalized = candidate.text.replace(Regex("\\s+"), " ").trim()
        val lower = normalized.lowercase(Locale.US)
        val wordCount = normalized.split(' ').count { it.isNotBlank() }
        val className = node.className?.toString()?.lowercase(Locale.US).orEmpty()
        val isHeading = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading

        val noisyExactLabels = setOf(
            "back", "home", "search", "share", "menu", "more options", "settings",
            "copy", "paste", "done", "cancel", "open", "close", "reload", "next", "previous",
            "sign in", "log in", "sign up", "subscribe", "skip to content", "accessibility"
        )
        if (normalized.length <= 32 && lower in noisyExactLabels) {
            return false
        }
        if (looksLikeAccessibilityUiJunkText(normalized)) {
            return false
        }

        val noisyPrefixLabels = listOf(
            "privacy", "terms", "cookie", "advertisement", "related", "recommended",
            "comments", "reply", "notifications", "open in app", "view all",
            "download app", "sign up for", "more from"
        )
        if (normalized.length <= 48 && !isShortArticleSentence(normalized) &&
            noisyPrefixLabels.any { lower == it || lower.startsWith("$it ") || lower.startsWith("$it:") }) {
            return false
        }

        if (
            className.contains("toolbar") ||
            className.contains("tabwidget") ||
            className.contains("bottomnavigation") ||
            className.contains("actionmenu") ||
            className.contains("chip")
        ) {
            return false
        }

        if (hasReadableChild(node, normalized, candidate.fromContentDescription)) {
            return false
        }

        if (className.contains("button") || className.contains("checkbox") || className.contains("switch")) {
            return normalized.length >= 70 && wordCount >= 10
        }

        if (looksLikeInlineAccessibilityPunctuationToken(normalized)) {
            return true
        }

        // Chrome can expose just the linked clause as a node. Apply the same
        // prose test used during merging before judging its length in isolation.
        if (node.isClickable && looksLikeProseLinkedSpan(normalized)) return true

        if (normalized.length >= 52 || wordCount >= 8 ||
            (wordCount >= 6 && (!node.isClickable || endsLikeWebSentence(normalized)))) {
            return true
        }
        if (!isHeading && wordCount < 6) {
            return if (node.isClickable) {
                looksLikeInlineLinkedAccessibilityText(normalized)
            } else {
                looksLikeInlineArticleAccessibilityText(normalized)
            }
        }

        if (isHeading || looksLikeCapturedTitle(normalized)) {
            return true
        }

        return false
    }

    private fun hasReadableChild(
        node: AccessibilityNodeInfo,
        nodeText: String,
        fromContentDescription: Boolean
    ): Boolean {
        if (fromContentDescription && node.isClickable) {
            return false
        }

        val normalizedNodeText = normalizeAccessibilityToken(nodeText)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                val childCandidate = resolveAccessibilityNodeTextCandidate(
                    rawText = child.text?.toString(),
                    rawContentDescription = child.contentDescription?.toString(),
                    isLink = child.isClickable
                ) ?: continue
                if (childCandidate.text.isBlank()) {
                    continue
                }

                val normalizedChildText = normalizeAccessibilityToken(childCandidate.text)
                if (normalizedChildText.isBlank()) {
                    continue
                }

                // A child exposing only a link is not a replacement for the
                // parent's whole sentence. Keep the parent in that case; the
                // collector suppresses child text already covered by it.
                if (normalizedChildText == normalizedNodeText) {
                    return true
                }
            } finally {
                child.recycle()
            }
        }
        return false
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun maybeTrackBrowserUrl(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString().orEmpty()
        if (!looksLikeBrowserPackage(packageName)) {
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastBrowserUrlTrackAttemptAtMs < BROWSER_URL_TRACK_THROTTLE_MS) {
            return
        }
        lastBrowserUrlTrackAttemptAtMs = nowMs

        val root = rootInActiveWindow ?: return
        // Background tracking runs while the user browses, on the main thread
        // that also delivers speech callbacks. Only the cheap view-id lookup is
        // used here; the full-tree search is reserved for the capture tap.
        val currentUrl = findBrowserUrlByViewId(root) ?: return
        val pageSignature = findBrowserPageSignature(root)
        rememberTrackedBrowserUrl(packageName, currentUrl, pageSignature)
    }

    private fun findBrowserUrlByViewId(root: AccessibilityNodeInfo): String? {
        val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
        for (idSuffix in BROWSER_URL_BAR_VIEW_ID_SUFFIXES) {
            val nodes = runCatching {
                root.findAccessibilityNodeInfosByViewId("$packageName:id/$idSuffix")
            }.getOrNull().orEmpty()
            try {
                for (node in nodes) {
                    val url = sequenceOf(node.text?.toString(), node.contentDescription?.toString())
                        .filterNotNull()
                        .flatMap { normalizeAccessibilityUrlCandidate(it).asSequence() }
                        .firstOrNull()
                    if (url != null) {
                        return url
                    }
                }
            } finally {
                nodes.forEach { it.recycle() }
            }
        }
        return null
    }

    private fun rememberTrackedBrowserUrl(
        packageName: String,
        url: String,
        pageSignature: String?
    ) {
        val normalizedPackageName = packageName.trim().lowercase(Locale.US)
        if (!looksLikeBrowserPackage(normalizedPackageName) || !looksLikeBrowserOpenableUrl(url)) {
            return
        }
        val normalizedPageSignature = pageSignature
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return

        lastTrackedBrowserUrl = TrackedBrowserUrl(
            packageName = normalizedPackageName,
            url = url,
            capturedAtMs = SystemClock.elapsedRealtime(),
            pageSignature = normalizedPageSignature
        )
    }

    private fun registerAccessibilityButtonCallbackIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || accessibilityButtonCallback != null) {
            return
        }

        accessibilityButtonCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                onAccessibilityButtonTapped()
            }
        }.also { callback ->
            accessibilityButtonController.registerAccessibilityButtonCallback(callback, mainHandler)
        }
    }

    // While Read! is reading aloud, a tap outside Read! opens the menu (playback
    // controls plus "Play now" / "Play later" for the page). Otherwise the tap
    // captures the page straight away, as it always did. A second tap closes
    // the menu.
    internal fun onAccessibilityButtonTapped() {
        if (activeCaptureSession != null) {
            cancelCapture()
            return
        }
        if (playbackMenu.isShowing) {
            playbackMenu.dismiss()
            return
        }
        if (playbackMenu.consumeRecentOutsideDismissal()) return
        // The shortcut can briefly leave accessibility focused on System UI.
        // Return the actual foreground task without fetching or reopening a URL.
        if (ForegroundReaderTask.moveToBack()) return
        val root = rootInActiveWindow
        val activePackage = root?.packageName?.toString()
        when {
            activePackage == packageName -> startActivity(ReaderAccessibilityIntents.createBackgroundReaderIntent(this))
            // On the home screen there is no page to capture: just open Read!.
            isHomeScreen(activePackage) -> openReadApp()
            playbackMenu.shouldOpen() -> playbackMenu.show(runCatching { shortcutBoundsOnScreen() }.getOrNull())
            else -> captureActiveWindowIntoRead(root = root)
        }
    }

    private fun isHomeScreen(activePackage: String?): Boolean {
        if (activePackage.isNullOrBlank()) {
            return false
        }
        val homePackage = runCatching {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }.getOrNull()
        return activePackage == homePackage
    }

    private fun bringReaderTaskToFront() {
        // This is a task switch, not a launcher tap or a document-open request.
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // Brings Read! to the front as the user left it (like tapping its icon).
    private fun openReadApp() {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ?: ReaderAccessibilityIntents.createOpenReaderIntent(this)
        runCatching { startActivity(launch) }
            .onFailure { Log.w(LOG_TAG, "Could not open Read! from the home screen", it) }
    }

    private fun unregisterAccessibilityButtonCallbackIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        accessibilityButtonCallback?.let { callback ->
            accessibilityButtonController.unregisterAccessibilityButtonCallback(callback)
        }
        accessibilityButtonCallback = null
    }
}

internal fun trimBrowserFallbackBlocks(
    blocks: List<String>,
    sourceLabel: String? = null
): List<String> {
    if (blocks.isEmpty()) {
        return emptyList()
    }

    val article = removeArticleWidgets(blocks, { it }, { _, text -> text })
    val withoutTicker = trimPublicationOpening(trimToRepeatedPublicationHeadline(article), { it }, { _, text -> text })
    val opening = trimTopicRailBeforeUrlHeadline(withoutTicker, sourceLabel)
    if (opening.isEmpty()) return emptyList()
    val startIndex = findBrowserFallbackStartIndex(opening)
    val afterStart = opening.drop(startIndex)
    val trimmed = mutableListOf<String>()
    val trimmedKeys = mutableListOf<String>()
    val seenBlockKeys = mutableSetOf<String>()
    var bodyStarted = false

    for ((index, block) in afterStart.withIndex()) {
        var normalized = block.replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ").trim()
        val terminalBoxTrim = trimEconomistAccessibilityTerminalBoxAndTail(normalized, sourceLabel)
        normalized = terminalBoxTrim.text
        normalized = stripInlineArticleChromeFragments(normalized, sourceLabel)
        if (normalized.isBlank()) {
            if (terminalBoxTrim.foundTerminalBox) {
                break
            }
            continue
        }

        val decision = classifyArticleChromeBlock(
            text = normalized,
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = bodyStarted,
            source = ArticleChromeSource.ACCESSIBILITY,
            sourceLabel = sourceLabel
        )
        when (decision.type) {
            ArticleChromeDecisionType.STOP_TERMINAL_TAIL -> {
                // Newsletter/series cards and stray footer menus also appear
                // MID-article in captures. If substantial prose still follows,
                // drop the card and keep reading instead of cutting the article.
                if (
                    decision.reason in ARTICLE_CHROME_RESCUABLE_TERMINAL_REASONS &&
                    hasSubstantialArticleBodyAhead(afterStart, index + 1) { text ->
                        ReaderBlock(ReaderBlockType.Paragraph, text)
                    }
                ) {
                    continue
                }
                break
            }
            ArticleChromeDecisionType.SKIP_INLINE_CHROME,
            ArticleChromeDecisionType.DROP_UNSAFE_JUNK -> continue
            ArticleChromeDecisionType.KEEP_ARTICLE -> Unit
        }

        // A caption travels as its own block right before a standalone credit line
        // ("President Biden at the White House on Tuesday." + "Doug Mills/The New
        // York Times"). Quoted or attributed sentences are body prose and exempt.
        val nextRawBlock = afterStart.getOrNull(index + 1)
        if (
            trimmed.isNotEmpty() &&
            nextRawBlock != null &&
            isStandalonePhotoCreditLine(nextRawBlock) &&
            looksLikeCaptionBeforeCreditLine(normalized)
        ) {
            continue
        }

        // Prefer a fuller paragraph unless the extra material is itself a control.
        val blockKey = normalizeAccessibilityToken(normalized)
        if (blockKey.length >= DUPLICATE_BROWSER_FALLBACK_KEY_MIN_LENGTH) {
            if (!seenBlockKeys.add(blockKey)) {
                continue
            }
            if (blockKey.length >= OVERLAP_DEDUPE_MIN_KEY_LENGTH) {
                val overlapIndex = trimmedKeys.indexOfFirst { existingKey ->
                    existingKey.length >= OVERLAP_DEDUPE_MIN_KEY_LENGTH &&
                        (existingKey.contains(blockKey) || blockKey.contains(existingKey))
                }
                if (overlapIndex >= 0) {
                    if (preferBrowserBlock(trimmed[overlapIndex], normalized)) {
                        trimmed[overlapIndex] = normalized
                        trimmedKeys[overlapIndex] = blockKey
                    }
                    continue
                }
            }
        }

        trimmedKeys += blockKey
        trimmed += normalized
        val trimmedIndex = trimmed.lastIndex
        if (
            !looksLikeBrowserFallbackIntroBlock(normalized, trimmedIndex) &&
            looksLikeBrowserFallbackBodyBlock(normalized)
        ) {
            bodyStarted = true
        }

        if (terminalBoxTrim.foundTerminalBox) {
            break
        }
    }

    return trimmed
}

private const val DUPLICATE_BROWSER_FALLBACK_KEY_MIN_LENGTH = 48
private const val OVERLAP_DEDUPE_MIN_KEY_LENGTH = 120
private const val STRONG_BROWSER_CAPTURE_MIN_CHARS = 1_500
private const val STRONG_BROWSER_CAPTURE_MIN_BODY_BLOCKS = 4

internal fun isThinBrowserCapture(
    browserUrl: String?,
    blocks: List<String>,
    capturedText: String
): Boolean {
    if (browserUrl == null) {
        return false
    }
    val bodyLikeBlocks = blocks.count { it.length >= 100 }
    return capturedText.length < STRONG_BROWSER_CAPTURE_MIN_CHARS ||
        bodyLikeBlocks < STRONG_BROWSER_CAPTURE_MIN_BODY_BLOCKS
}

private fun looksLikeCaptionBeforeCreditLine(normalized: String): Boolean {
    if (normalized.length !in 12..280) {
        return false
    }
    // Quotes and attribution verbs mark body prose, which can legitimately sit
    // directly above a credit line when an image has no caption of its own.
    if (
        normalized.contains('"') || normalized.contains('“') || normalized.contains('”') ||
        normalized.contains(" said") || normalized.contains(" says")
    ) {
        return false
    }
    return true
}

private fun findBrowserFallbackStartIndex(blocks: List<String>): Int {
    val candidateLimit = minOf(blocks.lastIndex, 5)
    var bestIndex = 0
    var bestScore = Int.MIN_VALUE
    for (index in 0..candidateLimit) {
        val score = scoreBrowserFallbackTitleCandidate(blocks, index)
        if (score > bestScore) {
            bestScore = score
            bestIndex = index
        }
    }

    return if (bestScore >= 55) bestIndex else 0
}

private fun scoreBrowserFallbackTitleCandidate(blocks: List<String>, index: Int): Int {
    val candidate = blocks.getOrNull(index)
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        .orEmpty()
    if (!looksLikeCapturedTitle(candidate)) {
        return Int.MIN_VALUE
    }

    val normalizedCandidate = normalizeAccessibilityToken(candidate)
    var score = 30 - (index * 4)
    val lower = candidate.lowercase(Locale.US)
    if (looksLikeBrowserChromeTitleText(lower)) {
        score -= 18
    }
    if (lower.contains(" - by ")) {
        score -= 14
    }
    if (blocks.take(index).any { previous ->
            val normalizedPrevious = normalizeAccessibilityToken(previous)
            normalizedPrevious.length > normalizedCandidate.length &&
                normalizedPrevious.contains(normalizedCandidate)
        }
    ) {
        score += 28
    }

    val next = blocks.getOrNull(index + 1).orEmpty()
    val next2 = blocks.getOrNull(index + 2).orEmpty()
    val next3 = blocks.getOrNull(index + 3).orEmpty()
    if (looksLikeBrowserFallbackSubtitle(next)) {
        score += 12
    }
    if (looksLikeBrowserFallbackMetadata(next) || looksLikeBrowserFallbackMetadata(next2)) {
        score += 18
    }
    if (
        looksLikeBrowserFallbackParagraph(next) ||
        looksLikeBrowserFallbackParagraph(next2) ||
        looksLikeBrowserFallbackParagraph(next3)
    ) {
        score += 14
    }

    return score
}

private fun looksLikeBrowserChromeTitleText(lower: String): Boolean {
    return lower.contains(".com") ||
        lower.contains("www.") ||
        lower.contains("substack") ||
        lower.contains("arg min") ||
        lower.contains(" - by ")
}

private fun looksLikeBrowserFallbackSubtitle(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    return normalized.length in 20..220 &&
        wordCount in 4..30 &&
        !looksLikeBrowserFallbackMetadata(normalized)
}

private fun looksLikeBrowserFallbackMetadata(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.isBlank()) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    if (lower.startsWith("by ") || lower.startsWith("published ")) {
        return true
    }

    return Regex(
        """\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)\b""",
        RegexOption.IGNORE_CASE
    ).containsMatchIn(normalized)
}

private fun looksLikeBrowserFallbackParagraph(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    return normalized.length >= 120 || wordCount >= 20
}

private fun looksLikeBrowserFallbackBodyBlock(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (
        normalized.isBlank() ||
        looksLikeBrowserFallbackMetadata(normalized) ||
        looksLikeCapturedTitle(normalized)
    ) {
        return false
    }

    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    return looksLikeBrowserFallbackParagraph(normalized) ||
        (
            normalized.length >= 80 &&
                wordCount >= 12 &&
                normalized.any { it.isLowerCase() } &&
                (normalized.contains('.') || normalized.contains(',') || normalized.contains(';') || normalized.contains(':'))
            )
}

private fun looksLikeBrowserFallbackIntroBlock(text: String, blockIndex: Int): Boolean {
    if (blockIndex > 2) {
        return false
    }

    val normalized = text.replace(Regex("\\s+"), " ").trim()
    return looksLikeCapturedTitle(normalized) ||
        looksLikeBrowserFallbackMetadata(normalized) ||
        looksLikeBrowserFallbackSubtitle(normalized)
}

private fun looksLikeBrowserFallbackSkippableChromeBlock(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    val lower = normalized.lowercase(Locale.US)
    if (looksLikeSubstackBrowserChromeBlock(normalized)) {
        return true
    }
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return true
    }

    if (lower == "media" || lower == "credit..." || lower == "credit") {
        return true
    }

    val chromePrefixes = listOf(
        "skip to site index",
        "new york times homepage",
        "site index",
        "site information navigation",
        "social media share buttons",
        "listen ·",
        "listen ",
        "give the times",
        "see more on:",
        "contact us",
        "site map",
        "subscriptions",
        "skip advertisement",
        "t brand studio",
        "nytco",
        "ready for more?"
    )
    if (chromePrefixes.any { lower == it || lower.startsWith(it) }) {
        return true
    }

    val chromeFragments = listOf(
        " skip to site index ",
        " new york times homepage ",
        " social media share buttons",
        " site information navigation",
        " skip advertisement",
        " t brand studio ",
        " nytco "
    )
    return chromeFragments.any { lower.contains(it) }
}

private fun looksLikeSubstackBrowserChromeBlock(text: String): Boolean {
    return looksLikeSubstackProfileOrRecommendationChrome(text)
}

private fun looksLikeBrowserFallbackBoundaryBlock(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim().lowercase(Locale.US)
    if (normalized.isBlank()) {
        return false
    }

    if (normalized.startsWith("comment by ") || normalized.startsWith("reply by ")) {
        return true
    }
    if (ACCESSIBILITY_REACTION_COUNT_REGEX.containsMatchIn(normalized)) {
        return true
    }
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return true
    }

    val markers = listOf(
        "discussion about this post",
        "select discussion type",
        "post preview for",
        "start your substack",
        "read distraction-free on",
        "listen to this post",
        "jot something down",
        "view comments",
        "view comment",
        "social media share buttons",
        "site index",
        "site information navigation",
        "skip to site index",
        "skip advertisement",
        "new york times homepage",
        "listen ·",
        "give the times",
        "see more on:",
        "contact us",
        "site map",
        "subscriptions",
        "t brand studio",
        "nytco",
        "comment by",
        "reply by",
        "leave a comment",
        "add a comment",
        "see all comments"
    )
    return markers.any { marker -> normalized == marker || normalized.startsWith("$marker ") || normalized.contains(marker) }
}

private fun looksLikeBrowserFallbackTerminalBoundaryBlock(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim().lowercase(Locale.US)
    if (normalized.isBlank()) {
        return false
    }

    if (normalized.startsWith("comment by ") || normalized.startsWith("reply by ")) {
        return true
    }

    // A full sentence that mentions footer phrases is article prose.
    if (endsLikeWebSentence(normalized)) {
        return false
    }

    val terminalPrefixes = listOf(
        "discussion about this post",
        "join the discussion",
        "start the conversation",
        "contact us",
        "site map",
        "site index",
        "site information",
        "subscriptions",
        "skip advertisement",
        "see more on:",
        "t brand studio",
        "nytco"
    )
    if (terminalPrefixes.any { normalized == it || normalized.startsWith(it) }) {
        return true
    }

    val terminalTokens = listOf(
        "contact us",
        "site map",
        "subscriptions",
        "skip advertisement",
        "privacy policy",
        "terms of service"
    )
    return terminalTokens.count { normalized.contains(it) } >= 2
}

private fun isShortAccessibilityProse(text: String) =
    isShortArticleSentence(text) || hasUncasedProse(text)

private fun looksLikeInlineLinkedAccessibilityText(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.length !in 2..72) return false
    val lower = normalized.lowercase(Locale.US)
    val blockedLabels = setOf(
        "back", "share", "reply", "comment", "comments", "menu", "search", "home", "next",
        "previous", "open", "close", "save", "follow", "subscribe", "like", "repost"
    )
    if (lower.trimEnd('.', '!', '?') in blockedLabels || looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    if (isShortAccessibilityProse(normalized)) return true

    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    if (wordCount !in 1..6) {
        return false
    }

    val letterCount = normalized.count(Char::isLetter)
    if (letterCount < maxOf(3, normalized.length / 2)) {
        return false
    }

    if (wordCount == 1) {
        return normalized.length >= 3 && normalized.firstOrNull()?.isLetter() == true
    }

    return true
}

private fun looksLikeInlineArticleAccessibilityText(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.length !in 2..72) return false
    val lower = normalized.lowercase(Locale.US)
    val blockedLabels = setOf(
        "back", "share", "reply", "comment", "comments", "menu", "search", "home", "next",
        "previous", "open", "close", "save", "follow", "subscribe", "like", "repost",
        "related", "recommended", "more", "view all"
    )
    if (lower in blockedLabels || looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    if (isShortAccessibilityProse(normalized)) return true

    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    if (wordCount !in 1..6) {
        return false
    }

    val letterCount = normalized.count(Char::isLetter)
    if (letterCount < maxOf(4, normalized.length / 2)) {
        return false
    }

    if (wordCount == 1) {
        return normalized.length >= 4 &&
            normalized.firstOrNull()?.isLetter() == true
    }

    val uppercaseInitials = normalized.split(Regex("\\s+"))
        .count { token -> token.firstOrNull()?.isUpperCase() == true }
    return uppercaseInitials >= 1 || normalized.contains(',')
}

private fun BrowserOpenFallbackCapture.withCapturedLinks(evidence: Collection<LinkEvidence>) =
    copy(links = resolveReaderLinks(text, evidence))

private data class AccessibilityCaptureSession(
    var allowDeliveryAt: Long = 0L,
    val linkEvidence: MutableSet<LinkEvidence> = linkedSetOf(),
    var fullyExposedAtStart: Boolean = false,
    var thinRetryDone: Boolean = false,
    var cyclesSinceCollect: Int = 0,
    // Re-finding the scroll target walks the whole tree; cache it per session.
    var scrollTargetNode: AccessibilityNodeInfo? = null,
    var blocks: List<String> = emptyList(),
    val seenTokens: MutableSet<String> = linkedSetOf(),
    val sourceLabel: String? = null,
    // The app the capture started in. If another app comes to the front
    // mid-capture (a call, an app switch), later passes must not read it.
    val packageName: String? = null,
    var scrollStepCount: Int = 0,
    var stalledScrollCount: Int = 0
)

private data class WindowCaptureSummary(
    val newBlockCount: Int,
    val sawTerminalFooter: Boolean,
    val combinedBlockCount: Int,
    val combinedChars: Int,
    val alreadyExposedEnough: Boolean
)

internal data class AccessibilityTextBlock(
    val text: String,
    val top: Int,
    val left: Int,
    val bottom: Int,
    val right: Int,
    val isHeading: Boolean,
    val isClickable: Boolean,
    val className: String,
    val packageName: String,
    val isVisibleToUser: Boolean = true
)

internal fun chooseAccessibilitySnapshotBlocks(
    visibleBlocks: List<String>,
    exposedBlocks: List<String>
): List<String> = exposedBlocks.ifEmpty { visibleBlocks }

private fun findBestScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var bestNode: AccessibilityNodeInfo? = null
    var bestScore = Double.NEGATIVE_INFINITY

    fun visit(node: AccessibilityNodeInfo, depth: Int = 0) {
        if (!node.isVisibleToUser) {
            return
        }

        if (node.isScrollable) {
            val score = scoreScrollableNode(node)
            if (score > bestScore) {
                bestNode?.recycle()
                bestNode = AccessibilityNodeInfo.obtain(node)
                bestScore = score
            }
        }

        for (index in 0 until node.childCount) {
            node.childWithPrefetch(index, depth)?.let { child ->
                try {
                    visit(child, depth + 1)
                } finally {
                    child.recycle()
                }
            }
        }
    }

    visit(root)
    return bestNode
}

private fun isLikelyAlreadyFullyExposed(
    visibleBlocks: List<String>,
    exposedBlocks: List<String>
): Boolean {
    if (exposedBlocks.isEmpty()) {
        return false
    }

    val visibleChars = visibleBlocks.sumOf { it.length }
    val exposedChars = exposedBlocks.sumOf { it.length }
    return exposedBlocks.size >= visibleBlocks.size + 4 &&
        exposedChars >= maxOf(1400, visibleChars + 800)
}

private fun scoreScrollableNode(node: AccessibilityNodeInfo): Double {
    val bounds = Rect().also(node::getBoundsInScreen)
    val width = (bounds.right - bounds.left).coerceAtLeast(0)
    val height = (bounds.bottom - bounds.top).coerceAtLeast(0)
    if (height < 180 || width < 120) {
        return Double.NEGATIVE_INFINITY
    }

    val className = node.className?.toString()?.lowercase(Locale.US).orEmpty()
    var score = height * 2.0 + width.toDouble()
    score += width.toDouble() * height.toDouble() / 2000.0

    if (className.contains("webview")) score += 900.0
    if (className.contains("recyclerview")) score += 700.0
    if (className.contains("scrollview")) score += 650.0
    if (className.contains("listview")) score += 500.0
    if (className.contains("nestedscrollview")) score += 550.0

    if (node.isClickable) {
        score -= 120.0
    }

    return score
}

internal fun mergeAccessibilityBlocks(
    blocks: List<AccessibilityTextBlock>,
    preserveSourceOrder: Boolean = false
): List<String> {
    if (blocks.isEmpty()) {
        return emptyList()
    }

    // Browsers emit accessibility nodes in DOM order — the true reading order.
    // Re-sorting by geometry tears inline links (inflated touch bounds) out of
    // their sentences and clusters them into junk blocks on link-dense pages.
    // The geometric sort remains for non-browser apps with arbitrary layouts.
    val opening = if (preserveSourceOrder) {
        trimToCorroboratedHeading(blocks, { it.text }, { it.isHeading })
    } else blocks
    val readable = opening.filterNot(::looksLikeNoisyAccessibilityBlock)
    val deduplicated = if (preserveSourceOrder) {
        // Repeated words/names at different positions belong to different
        // sentences. Deduplicate only the same text at the same location.
        readable.distinctBy { listOf(it.text, it.top, it.left, it.bottom, it.right) }
    } else {
        readable.distinctBy { normalizeAccessibilityToken(it.text) }
    }
    val ordered = if (preserveSourceOrder) {
        deduplicated
    } else {
        deduplicated.sortedWith(::compareAccessibilityBlocksForReadingOrder)
    }

    val merged = mutableListOf<AccessibilityTextBlock>()
    for (block in ordered) {
        val previous = merged.lastOrNull()
        if (previous != null && shouldMergeAccessibilityBlocks(previous, block)) {
            merged[merged.lastIndex] = previous.copy(
                text = joinAccessibilityBlockText(previous.text, block.text),
                bottom = maxOf(previous.bottom, block.bottom),
                right = maxOf(previous.right, block.right),
                isHeading = previous.isHeading && block.isHeading,
                isClickable = previous.isClickable && block.isClickable
            )
        } else if (!preserveSourceOrder && previous != null && shouldReverseMergeAccessibilityBlocks(previous, block)) {
            merged[merged.lastIndex] = previous.copy(
                text = joinAccessibilityBlockText(block.text, previous.text),
                top = minOf(previous.top, block.top),
                left = minOf(previous.left, block.left),
                bottom = maxOf(previous.bottom, block.bottom),
                right = maxOf(previous.right, block.right),
                isHeading = previous.isHeading && block.isHeading,
                isClickable = previous.isClickable && block.isClickable
            )
        } else {
            merged += block
        }
    }

    return repairSplitSentenceAccessibilityBlocks(
        filterInlineAccessibilityNoise(trimPeripheralAccessibilityBlocks(merged))
            .map { it.text.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }
    )
}

// Inline links split a paragraph into [before]["Hippocrates himself wrote"][after]
// when the geometric merge misses them (link nodes carry inflated touch bounds).
// Re-join textually: a block whose predecessor ends mid-sentence is absorbed when
// it starts lowercase, or when it is a short span itself bridging to a lowercase
// continuation — the lookahead keeps kickers and labels off the end of headlines.
internal fun repairSplitSentenceAccessibilityBlocks(blocks: List<String>): List<String> {
    if (blocks.size < 2) {
        return blocks
    }

    val repaired = mutableListOf<String>()
    blocks.forEachIndexed { index, block ->
        val previous = repaired.lastOrNull()
        val previousLast = previous?.trimEnd()?.lastOrNull()
        val previousEndsMidSentence = previousLast != null &&
            (previousLast.isLowerCase() || previousLast == ',')
        val startsLowercase = block.firstOrNull()?.isLowerCase() == true
        val nextStartsLowercase = blocks.getOrNull(index + 1)?.firstOrNull()?.isLowerCase() == true
        val endsMidSentence = !endsLikeWebSentence(block)
        val shortSpanShape = block.length in 3..72 &&
            block.split(' ').count { it.isNotBlank() } <= 6
        val looksLikeBridgingSpan = nextStartsLowercase &&
            endsMidSentence &&
            (shortSpanShape || looksLikeProseLinkedSpan(block))

        if (previous != null && previousEndsMidSentence && (startsLowercase || looksLikeBridgingSpan)) {
            repaired[repaired.lastIndex] = joinAccessibilityBlockText(previous, block)
        } else {
            repaired += block
        }
    }
    return repaired
}

private fun compareAccessibilityBlocksForReadingOrder(
    first: AccessibilityTextBlock,
    second: AccessibilityTextBlock
): Int {
    val sameVisualLine =
        first.top <= second.bottom + 12 &&
            first.bottom >= second.top - 12 &&
            abs(first.top - second.top) <= 14
    if (sameVisualLine) {
        val firstContinuation = looksLikeAccessibilityLineContinuation(first)
        val secondContinuation = looksLikeAccessibilityLineContinuation(second)
        if (firstContinuation != secondContinuation) {
            return if (firstContinuation) 1 else -1
        }

        if (abs(first.left - second.left) <= 16) {
            val firstHeight = (first.bottom - first.top).coerceAtLeast(0)
            val secondHeight = (second.bottom - second.top).coerceAtLeast(0)
            val heightComparison = firstHeight.compareTo(secondHeight)
            if (heightComparison != 0) {
                return heightComparison
            }
        }

        val leftComparison = first.left.compareTo(second.left)
        if (leftComparison != 0) {
            return leftComparison
        }
    }

    val topComparison = first.top.compareTo(second.top)
    if (topComparison != 0) {
        return topComparison
    }

    val leftComparison = first.left.compareTo(second.left)
    if (leftComparison != 0) {
        return leftComparison
    }

    return (second.bottom - second.top).compareTo(first.bottom - first.top)
}

private fun looksLikeAccessibilityLineContinuation(block: AccessibilityTextBlock): Boolean {
    val normalized = block.text.replace(Regex("\\s+"), " ").trimStart()
    val firstChar = normalized.firstOrNull() ?: return false
    if (firstChar in setOf(',', ';', ':', '.', ')', ']', '}')) {
        return true
    }

    if (!firstChar.isLowerCase()) {
        return false
    }

    val wordCount = normalized.split(Regex("\\s+")).count { it.isNotBlank() }
    return normalized.length >= 40 || wordCount >= 7
}

private fun looksLikeInlineAccessibilityPunctuationToken(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    return normalized.isNotEmpty() && normalized.all { it in ".,;:!?" }
}

internal fun shouldMergeAccessibilityBlocks(
    previous: AccessibilityTextBlock,
    next: AccessibilityTextBlock
): Boolean {
    if (previous.isHeading || next.isHeading) {
        return false
    }

    if (looksLikeSeparateUiBlock(previous.text) || looksLikeSeparateUiBlock(next.text)) {
        return false
    }

    val sameLineOverlap =
        next.top <= previous.bottom + 12 &&
            next.bottom >= previous.top - 12
    val previousLooksLikeContainer =
        (previous.right - previous.left).coerceAtLeast(0) >= 400 ||
            (previous.bottom - previous.top).coerceAtLeast(0) >= 100
    val sameLineInlineContinuation =
        sameLineOverlap &&
            (next.left - previous.right) in -8..160
    val nestedInlineFragment =
        sameLineOverlap &&
            previousLooksLikeContainer &&
            next.left >= previous.left - 12 &&
            next.right <= previous.right + 12 &&
            (
                looksLikeInlineLinkedAccessibilityText(next.text) ||
                    looksLikeInlineArticleAccessibilityText(next.text) ||
                    looksLikeInlineAccessibilityPunctuationToken(next.text) ||
                    looksLikeAccessibilityLineContinuation(next)
            )
    val fullWidthContinuation =
        sameLineOverlap &&
            previousLooksLikeContainer &&
            looksLikeAccessibilityLineContinuation(next) &&
            next.left <= previous.left + 24 &&
            next.right >= previous.right - 24
    val verticalGap = next.top - previous.bottom
    if (!sameLineInlineContinuation && !nestedInlineFragment && !fullWidthContinuation && verticalGap !in -6..42) {
        return false
    }

    if (!sameLineInlineContinuation && !nestedInlineFragment && !fullWidthContinuation && abs(previous.left - next.left) > 96) {
        return false
    }

    val previousEndsSentence = endsLikeWebSentence(previous.text)
    val nextStartsLowercase = next.text.firstOrNull()?.isLowerCase() == true
    if (!previousEndsSentence) {
        return true
    }

    return previous.text.length < 110 && nextStartsLowercase
}

private fun shouldReverseMergeAccessibilityBlocks(
    previous: AccessibilityTextBlock,
    next: AccessibilityTextBlock
): Boolean {
    if (previous.isHeading || next.isHeading) {
        return false
    }

    val sameLineReverseContinuation =
        next.top <= previous.bottom + 12 &&
            next.bottom >= previous.top - 12 &&
            (previous.left - next.right) in -8..48
    if (!sameLineReverseContinuation) {
        return false
    }

    return looksLikeInlineLinkedAccessibilityText(next.text) ||
        looksLikeInlineLinkedAccessibilityText(previous.text)
}

internal fun joinAccessibilityBlockText(previous: String, next: String): String {
    val trimmedPrevious = previous.trim()
    val trimmedNext = next.trim()
    val shouldJoinWithoutSpace =
        trimmedPrevious.endsWith("/") ||
            trimmedPrevious.endsWith("\u2014") ||
            trimmedPrevious.endsWith("\u2013")
    if (trimmedPrevious.isBlank()) {
        return trimmedNext
    }
    if (trimmedNext.isBlank()) {
        return trimmedPrevious
    }

    return when {
        trimmedPrevious.endsWith("-") && trimmedNext.firstOrNull()?.isLowerCase() == true -> {
            trimmedPrevious.dropLast(1) + trimmedNext
        }

        shouldJoinWithoutSpace -> {
            trimmedPrevious + trimmedNext
        }

        trimmedPrevious.endsWith("/") || trimmedPrevious.endsWith("—") || trimmedPrevious.endsWith("–") -> {
            trimmedPrevious + trimmedNext
        }

        else -> "$trimmedPrevious $trimmedNext"
    }.replace(Regex("\\s+"), " ")
        .replace(Regex("""\s+([,.;:!?])"""), "$1")
        .trim()
}

internal fun looksLikeNoisyAccessibilityBlock(block: AccessibilityTextBlock): Boolean {
    val text = block.text.replace(Regex("\\s+"), " ").trim()
    val lower = text.lowercase(Locale.US)
    val wordCount = text.split(' ').count { it.isNotBlank() }

    // Image nodes expose their alt text as the block text; alt descriptions are
    // never article body and read as long spurious "descriptions".
    if (block.className.lowercase(Locale.US).contains("image")) {
        return true
    }

    // Single words match only as the entire block: "Like most economists, she…"
    // and "Save for the tariff question, talks went smoothly." are prose.
    val exactOnlyLabels = setOf("save", "like", "repost", "subscribe", "advertisement")
    if (lower in exactOnlyLabels) {
        return true
    }

    val badPatterns = listOf(
        "sign in", "log in", "sign up", "privacy policy", "cookie policy", "terms of service",
        "skip to content", "open menu", "close menu", "table of contents", "see all comments",
        "show more replies",
        "open in app", "download app", "view all", "copy link"
    )
    if (badPatterns.any { lower == it || (text.length <= 64 && lower.startsWith("$it ") && !isShortArticleSentence(text)) }) {
        return true
    }
    if (looksLikeAccessibilityUiJunkText(text)) {
        return true
    }

    if (block.packageName.lowercase(Locale.US).contains("systemui")) {
        return true
    }

    if (block.isClickable && text.length < 36 && wordCount < 6 && !looksLikeInlineLinkedAccessibilityText(text)) {
        return true
    }

    val looksLikeInlineArticleText =
        (block.isClickable && looksLikeInlineLinkedAccessibilityText(text)) ||
            (!block.isClickable && looksLikeInlineArticleAccessibilityText(text))
    if (
        text.length < 18 &&
        wordCount < 3 &&
        !block.isHeading &&
        !looksLikeInlineArticleText &&
        !looksLikeInlineAccessibilityPunctuationToken(text)
    ) {
        return true
    }

    return false
}

private fun trimPeripheralAccessibilityBlocks(blocks: List<AccessibilityTextBlock>): List<AccessibilityTextBlock> {
    if (blocks.isEmpty()) {
        return emptyList()
    }

    val firstSubstantialIndex = blocks.indexOfFirst(::isSubstantialAccessibilityBlock)
    val lastSubstantialIndex = blocks.indexOfLast(::isSubstantialAccessibilityBlock)
    if (firstSubstantialIndex < 0 || lastSubstantialIndex < firstSubstantialIndex) {
        return blocks
    }

    val trimmed = blocks.filterIndexed { index, block ->
        when {
            index < firstSubstantialIndex -> shouldKeepLeadingAccessibilityBlock(block)
            index > lastSubstantialIndex -> shouldKeepTrailingAccessibilityBlock(block)
            else -> true
        }
    }

    return trimmed.ifEmpty { blocks }
}

private fun filterInlineAccessibilityNoise(blocks: List<AccessibilityTextBlock>): List<AccessibilityTextBlock> {
    if (blocks.size < 3) {
        return blocks
    }

    val substantialBlocks = blocks.filter(::isSubstantialAccessibilityBlock)
    if (substantialBlocks.isEmpty()) {
        return blocks
    }

    val anchorLeft = substantialBlocks
        .map { it.left }
        .sorted()
        .let { sorted -> sorted[sorted.size / 2] }
    val anchorWidth = substantialBlocks
        .map { (it.right - it.left).coerceAtLeast(0) }
        .sorted()
        .let { sorted -> sorted[sorted.size / 2] }

    return blocks.filterIndexed { index, block ->
        shouldKeepAccessibilityBlock(
            previous = blocks.getOrNull(index - 1),
            current = block,
            next = blocks.getOrNull(index + 1),
            anchorLeft = anchorLeft,
            anchorWidth = anchorWidth
        )
    }
}

private fun shouldKeepAccessibilityBlock(
    previous: AccessibilityTextBlock?,
    current: AccessibilityTextBlock,
    next: AccessibilityTextBlock?,
    anchorLeft: Int,
    anchorWidth: Int
): Boolean {
    if (current.isHeading || isSubstantialAccessibilityBlock(current)) {
        return true
    }

    val normalized = current.text.replace(Regex("\\s+"), " ").trim()
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    val width = (current.right - current.left).coerceAtLeast(0)
    val leftDelta = abs(current.left - anchorLeft)
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    val inlineNoiseBetweenParagraphs =
        previous != null &&
            next != null &&
            isSubstantialAccessibilityBlock(previous) &&
            isSubstantialAccessibilityBlock(next) &&
            !current.isClickable &&
            wordCount <= 8 &&
            normalized.length <= 52 &&
            leftDelta >= 100

    if (inlineNoiseBetweenParagraphs) {
        return false
    }

    // A linked span from inside a sentence sits at an arbitrary horizontal
    // position, so no left-edge requirement: being sandwiched between two
    // substantial paragraphs is the signal that it is body text, not a nav row.
    if (
        current.isClickable &&
        looksLikeInlineLinkedAccessibilityText(normalized) &&
        previous != null &&
        next != null &&
        isSubstantialAccessibilityBlock(previous) &&
        isSubstantialAccessibilityBlock(next)
    ) {
        return true
    }

    // Short spans ("the Hadza") split a sentence into short fragments, so the
    // substantial-neighbor test fails; mid-sentence context is the real signal.
    // A kicker between a headline and a paragraph never sees a lowercase
    // continuation, and label rows follow sentence-final punctuation.
    if (current.isClickable && looksLikeInlineLinkedAccessibilityText(normalized)) {
        if (isSingleWordArticleSentence(normalized) && previous != null && next != null) return true
        val nextText = next?.text?.replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ")?.trim()
        if (nextText?.firstOrNull()?.isLowerCase() == true) {
            return true
        }
        val previousLast = previous?.text
            ?.replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ")
            ?.trimEnd()
            ?.lastOrNull()
        val previousEndsMidSentence = previousLast != null &&
            (previousLast.isLowerCase() || previousLast == ',')
        val currentEndsSentence = normalized.lastOrNull() in setOf('.', '!', '?')
        if (previousEndsMidSentence && currentEndsSentence) {
            return true
        }
    }

    // Longer linked passages ("one of the most concerning studies … from the
    // Whitehall II study") exceed the inline-span shape but are unmistakably
    // prose: mostly lowercase words. Nav links and recirculation headlines are
    // title-cased and stay droppable.
    if (current.isClickable && looksLikeProseLinkedSpan(normalized)) {
        return true
    }

    if (current.isClickable && normalized.length <= 60 && wordCount <= 10) {
        return false
    }

    if (leftDelta >= 120 && normalized.length <= 90 && width <= (anchorWidth * 0.55f).toInt()) {
        return false
    }

    return true
}

internal fun looksLikeProseLinkedSpan(text: String): Boolean {
    val normalized = text.replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ").trim()
    if (normalized.length !in 12..120) {
        return false
    }
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    val tokens = normalized.split(' ').filter { it.isNotBlank() }
    if (tokens.size !in 3..16) {
        return false
    }
    val lowercaseInitialTokens = tokens.count { it.firstOrNull()?.isLowerCase() == true }
    return lowercaseInitialTokens >= maxOf(2, (tokens.size * 3 + 4) / 5)
}

private fun isSubstantialAccessibilityBlock(block: AccessibilityTextBlock): Boolean {
    if (block.isHeading) {
        return false
    }

    val normalized = block.text.replace(Regex("\\s+"), " ").trim()
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    return normalized.length >= 120 || wordCount >= 18
}

private fun shouldKeepLeadingAccessibilityBlock(block: AccessibilityTextBlock): Boolean {
    val normalized = block.text.replace(Regex("\\s+"), " ").trim()
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    return block.isHeading || looksLikeCapturedTitle(normalized) ||
        (!block.isClickable && ((normalized.length >= 40 && wordCount >= 6) || isShortAccessibilityProse(normalized)))
}

private fun shouldKeepTrailingAccessibilityBlock(block: AccessibilityTextBlock): Boolean {
    val normalized = block.text.replace(Regex("\\s+"), " ").trim()
    if (looksLikeAccessibilityUiJunkText(normalized)) {
        return false
    }
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    return !block.isClickable && (normalized.length >= 60 || wordCount >= 10 || isShortAccessibilityProse(normalized))
}

private fun looksLikeSeparateUiBlock(text: String): Boolean {
    val lower = text.lowercase(Locale.US).trim()
    if (looksLikeAccessibilityUiJunkText(text)) {
        return true
    }
    return listOf(
        "share", "reply", "comment", "menu", "search", "home", "back", "next", "previous"
    ).any { lower == it }
}

private fun looksLikeAccessibilityUiJunkText(text: String): Boolean {
    val normalized = stripEmbeddedPhotoCaption(text.replace(Regex("\\s+"), " ").trim())
    if (normalized.isBlank() || normalized.length > 180) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    val exactLabels = setOf(
        "comments", "comment", "replies", "reply", "restacks", "restack", "likes", "like",
        "reposts", "repost", "share", "save", "subscribe", "select discussion type", "open in app",
        "jot something down", "discussion about this post", "read in app", "open in the app",
        "media", "credit", "credit...", "site index", "site map", "give the times", "skip advertisement"
    )
    if (isActionLabel(lower, exactLabels)) {
        return true
    }

    val prefixLabels = listOf(
        "view comments",
        "view comment",
        "comment by ",
        "reply by ",
        "post preview for ",
        "start your substack",
        "read distraction-free on",
        "listen to this post",
        "listen in the app",
        "read in the app",
        "listen ·",
        "share article",
        "social media share buttons",
        "copy link",
        "leave a comment",
        "add a comment",
        "show more replies",
        "see all comments",
        "join the discussion",
        "start the conversation",
        "skip to site index",
        "new york times homepage",
        "site information navigation",
        "give the times",
        "see more on:",
        "t brand studio",
        "nytco",
        "photo by ",
        "photograph by ",
        "photo illustration by ",
        "image credit",
        "photo credit",
        "illustration by ",
        "video by ",
        "source: "
    )
    if (prefixLabels.any { lower.startsWith(it) } ||
        (!endsLikeWebSentence(normalized) && listOf("contact us", "site map", "subscriptions").any { lower.startsWith(it) })) {
        return true
    }

    if (lower.startsWith("view ") && lower.contains(" profile")) {
        return true
    }

    if (ACCESSIBILITY_REACTION_LABEL_REGEX.matches(lower)) {
        return true
    }

    if (ACCESSIBILITY_REACTION_COUNT_REGEX.containsMatchIn(lower)) {
        return true
    }

    if (ACCESSIBILITY_SHORT_COUNT_LABEL_REGEX.matches(lower)) {
        return true
    }

    if (looksLikeAccessibilityMediaCreditOrCaption(normalized)) {
        return true
    }

    return false
}

private fun looksLikeAccessibilityMediaCreditOrCaption(text: String): Boolean {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.length > 220) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    val mediaCreditMarkers = listOf(
        "getty images",
        "ap photo",
        "associated press photo",
        "bloomberg via getty",
        "image via",
        "photo courtesy",
        "courtesy of"
    )
    if (mediaCreditMarkers.any { lower.contains(it) }) {
        return true
    }

    return lower.startsWith("caption:") ||
        lower.startsWith("image:") ||
        lower.startsWith("credit:") ||
        lower.startsWith("credits:") ||
        lower.startsWith("source:") ||
        lower.contains(" photo credit ") ||
        lower.contains(" image credit ") ||
        lower.endsWith(" / getty images") ||
        lower.endsWith(" - getty images")
}

private data class AccessibilityTerminalBoxTrim(
    val text: String,
    val foundTerminalBox: Boolean
)

private fun trimEconomistAccessibilityTerminalBoxAndTail(
    text: String,
    sourceLabel: String?
): AccessibilityTerminalBoxTrim {
    if (!isEconomistAccessibilitySource(sourceLabel)) {
        return AccessibilityTerminalBoxTrim(text, foundTerminalBox = false)
    }

    val normalized = text.replace(Regex("\\s+"), " ").trim()
    val lower = normalized.lowercase(Locale.US)
    if (lower in setOf("black rectangle", "black square", "black box")) {
        return AccessibilityTerminalBoxTrim("", foundTerminalBox = true)
    }

    val match = ACCESSIBILITY_ECONOMIST_TERMINAL_BOX_REGEX.find(normalized)
        ?: return AccessibilityTerminalBoxTrim(text, foundTerminalBox = false)
    return AccessibilityTerminalBoxTrim(
        text = normalized.substring(0, match.range.first).trim(),
        foundTerminalBox = true
    )
}

private fun isEconomistAccessibilitySource(sourceLabel: String?): Boolean {
    val normalized = sourceLabel?.lowercase(Locale.US).orEmpty()
    if (normalized.isBlank()) {
        return false
    }
    val host = runCatching { URI(sourceLabel).host?.lowercase(Locale.US).orEmpty() }
        .getOrDefault("")
    return host == "economist.com" ||
        host.endsWith(".economist.com") ||
        host == "theeconomist.com" ||
        host.endsWith(".theeconomist.com") ||
        normalized.contains("economist.com/")
}

internal fun normalizeAccessibilityToken(text: String): String {
    return text
        .lowercase(Locale.US)
        .replace(ACCESSIBILITY_WHITESPACE_RUN_REGEX, " ")
        .replace(ACCESSIBILITY_NON_ALNUM_SPACE_REGEX, "")
        .trim()
}

// Compiled once: these run per captured block during capture and trimming.
private val ACCESSIBILITY_WHITESPACE_RUN_REGEX = Regex("""\s+""")
// Unicode-aware so non-Latin captures are not reduced to blank tokens and dropped.
private val ACCESSIBILITY_NON_ALNUM_SPACE_REGEX = Regex("""[^\p{L}\p{N} ]""")

private fun looksLikeCapturedTitle(text: String): Boolean {
    if (text.length !in 6..140) {
        return false
    }

    val wordCount = text.split(Regex("\\s+")).count()
    if (wordCount !in 2..18) {
        return false
    }

    if (text.endsWith(".") || text.endsWith("?") || text.endsWith("!")) {
        return false
    }

    return text.any { it.isUpperCase() }
}
