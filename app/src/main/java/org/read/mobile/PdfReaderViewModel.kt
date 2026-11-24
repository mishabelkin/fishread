package org.read.mobile

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.text.format.Formatter
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.roundToInt

private const val SUMMARY_PROGRESS_ESTIMATE_MS = 120_000L
private const val SUMMARY_PREPARING_PHASE_MS = 2_500L
private const val OPEN_URL_LOG_TAG = "ReadOpenUrl"
private const val QUEUE_REMOTE_OPEN_BUDGET_MS = 45_000L
private const val MAX_PREVIOUS_DOCUMENTS = 10
private const val AUTO_PLAY_MAX_WAIT_MS = 120_000L
private val BARE_DOMAIN_URL_REGEX = Regex("""(?i)^(?:www\.)?[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,}(?:[/?#]\S*)?$""")

class PdfReaderViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ReaderStorageRepository(application)
    private val cleanupModelRepository = LocalCleanupModelRepository(application)
    private val documentLoader = ReaderDocumentLoader(application)
    private val cleanupPipeline = ReaderDocumentCleanupPipeline(application)
    private val summaryPipeline = ReaderDocumentSummaryPipeline(application)
    private val cleanupSettingsRepository = ReaderCleanupSettingsRepository(application)

    private val _uiState = MutableStateFlow(PdfReaderUiState())
    val uiState: StateFlow<PdfReaderUiState> = _uiState

    // Monotonic token for explicit document opens. Every async open pipeline
    // (and the startup restore) may publish its document or persist "last
    // opened" side effects only while its generation is still current — a
    // newer open invalidates everything in flight, so a slow older open can
    // never overwrite the document the user asked for last. All access stays
    // on the main dispatcher.
    private var openGeneration = 0

    private fun beginDocumentOpen(): Int = ++openGeneration

    private fun isCurrentOpen(generation: Int): Boolean = generation == openGeneration

    private val listeningQueueProvider: suspend (String) -> ReaderDocument? = { finishedSourceLabel ->
        openNextFromReadingList(finishedSourceLabel)
    }

    override fun onCleared() {
        if (ReaderListeningQueue.nextDocumentProvider === listeningQueueProvider) {
            ReaderListeningQueue.nextDocumentProvider = null
        }
        super.onCleared()
    }

    // Called by the playback service when a document ends. Marks it done in
    // "To read", opens the next unfinished item (cache first, then network),
    // shows it, and returns it so the service can keep reading.
    private suspend fun openNextFromReadingList(finishedSourceLabel: String): ReaderDocument? {
        var readingList = _uiState.value.readingList
        readingList.firstOrNull { it.sourceLabel == finishedSourceLabel && !it.isDone }?.let { finished ->
            readingList = withContext(Dispatchers.IO) { repository.setReadingListDone(finished, true) }
            _uiState.update { it.copy(readingList = readingList) }
        }

        for (candidate in nextReadingListCandidatesForHeuristics(readingList, finishedSourceLabel).take(3)) {
            val document = loadDocumentForListeningQueue(candidate.sourceLabel) ?: continue
            if (document.displayBlocks.isEmpty()) {
                continue
            }
            val generation = beginDocumentOpen()
            val history = persistOpenedDocument(document)
            if (!isCurrentOpen(generation)) {
                return null
            }
            requestOpenReaderScreen()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    loadingMessage = "",
                    document = document,
                    pendingBookmark = null,
                    errorMessage = null,
                    snackbarMessage = app.getString(R.string.message_queue_now_reading, document.title),
                    history = history
                )
            }
            maybeStartBackgroundCleanup(document)
            return document
        }
        return null
    }

    private suspend fun loadDocumentForListeningQueue(sourceLabel: String): ReaderDocument? {
        withContext(Dispatchers.IO) { repository.loadUsableCachedDocumentForSource(sourceLabel) }
            ?.let { return it }
        return runCatching {
            when {
                sourceLabel.startsWith("http://") || sourceLabel.startsWith("https://") ->
                    withTimeoutOrNull(QUEUE_REMOTE_OPEN_BUDGET_MS) {
                        runInterruptible(Dispatchers.IO) { documentLoader.loadFromUrl(sourceLabel) }
                    }
                ReaderAccessibilityIntents.isCapturedTextSourceLabel(sourceLabel) -> null
                else -> withContext(Dispatchers.IO) {
                    documentLoader.loadFromUri(app.contentResolver, Uri.parse(sourceLabel))
                }
            }
        }.onFailure { Log.w(OPEN_URL_LOG_TAG, "Queue could not open $sourceLabel", it) }
            .getOrNull()
            ?.also { document -> withContext(Dispatchers.IO) { repository.saveDocumentCache(document) } }
    }

    private var lastShownDocument: PreviousDocumentEntry? = null
    private var pendingBackTargetSourceLabel: String? = null

    // "Play now" bookkeeping: the open that must finish before reading starts,
    // and the document that was on screen when it was requested (a re-capture
    // of the same page publishes a new instance).
    private var autoPlayGeneration = -1
    private var autoPlayDocumentAtRequest: ReaderDocument? = null
    private var autoPlayPlaysCurrent = false
    private var autoPlayRequestedAtMs = 0L

    // Call right after starting the open that "Play now" belongs to, or with
    // playCurrent = true when the captured page is the document already open.
    fun requestAutoPlay(playCurrent: Boolean) {
        autoPlayGeneration = openGeneration
        autoPlayDocumentAtRequest = _uiState.value.document
        autoPlayPlaysCurrent = playCurrent
        autoPlayRequestedAtMs = android.os.SystemClock.elapsedRealtime()
        _uiState.update { it.copy(autoPlayRequestId = it.autoPlayRequestId + 1L) }
    }

    // Returns the document to start reading once the requested open has put it
    // on screen (consuming the request), or null while it is still loading.
    fun takeAutoPlayDocument(): ReaderDocument? {
        val state = _uiState.value
        if (state.autoPlayRequestId == 0L || autoPlayRequestedAtMs == 0L) {
            return null
        }
        if (android.os.SystemClock.elapsedRealtime() - autoPlayRequestedAtMs > AUTO_PLAY_MAX_WAIT_MS ||
            autoPlayGeneration != openGeneration
        ) {
            // The open failed, timed out, or another open replaced it.
            autoPlayRequestedAtMs = 0L
            autoPlayDocumentAtRequest = null
            return null
        }
        val document = state.document ?: return null
        if (state.isLoading) {
            return null
        }
        if (!autoPlayPlaysCurrent && document === autoPlayDocumentAtRequest) {
            return null
        }
        autoPlayRequestedAtMs = 0L
        autoPlayDocumentAtRequest = null
        return document
    }

    init {
        ReaderListeningQueue.nextDocumentProvider = listeningQueueProvider
        // "Play later" adds to the list from the accessibility service.
        viewModelScope.launch {
            ReadingListChanges.version.drop(1).collect {
                val readingList = withContext(Dispatchers.IO) { repository.readingListEntries() }
                _uiState.update { it.copy(readingList = readingList) }
            }
        }
        // Every time a different document replaces the one on screen, remember
        // the one left behind (unless this change IS a step back). Loading
        // states (document == null) and in-place updates of the same document
        // (cleanup, summary) do not count.
        viewModelScope.launch {
            _uiState
                .map { it.document }
                .distinctUntilChangedBy { it?.sourceLabel }
                .collect { document ->
                    if (document == null) {
                        return@collect
                    }
                    val previous = lastShownDocument
                    lastShownDocument = PreviousDocumentEntry(document.sourceLabel, document.title)
                    if (previous == null || previous.sourceLabel == document.sourceLabel) {
                        return@collect
                    }
                    if (pendingBackTargetSourceLabel == document.sourceLabel) {
                        pendingBackTargetSourceLabel = null
                        return@collect
                    }
                    pendingBackTargetSourceLabel = null
                    _uiState.update { state ->
                        state.copy(
                            previousDocuments = (
                                state.previousDocuments.filterNot {
                                    it.sourceLabel == document.sourceLabel || it.sourceLabel == previous.sourceLabel
                                } + previous
                                ).takeLast(MAX_PREVIOUS_DOCUMENTS)
                        )
                    }
                }
        }
        // Startup restore parses the cached document JSON — off the main thread so
        // the first frame is not blocked behind disk I/O.
        viewModelScope.launch {
            val initialState = withContext(Dispatchers.IO) { repository.loadInitialState() }
            // An open that started while the restore was reading disk owns the
            // screen; the restore then only contributes the lists.
            val restoreOwnsDocument = openGeneration == 0
            _uiState.update {
                it.copy(
                    history = if (it.history.isEmpty()) initialState.history else it.history,
                    bookmarks = initialState.bookmarks,
                    readingList = initialState.readingList,
                    document = if (restoreOwnsDocument) initialState.restoredDocument else it.document,
                    urlInput = if (restoreOwnsDocument) "" else it.urlInput
                )
            }
            if (restoreOwnsDocument) {
                initialState.restoredDocument?.let(::maybeStartBackgroundCleanup)
            }
        }
    }

    // History/last-opened writes belong on IO and outside _uiState.update: a state
    // update lambda can re-execute under contention, which would repeat disk writes.
    private suspend fun persistOpenedDocument(document: ReaderDocument): List<HistoryEntry> {
        return withContext(Dispatchers.IO) {
            repository.rememberLastOpened(document)
            repository.saveHistoryForDocument(document)
        }
    }

    fun setUrl(url: String) {
        _uiState.update { it.copy(urlInput = url.trim()) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun requestOpenReaderScreen() {
        _uiState.update { state ->
            state.copy(openReaderScreenRequestId = state.openReaderScreenRequestId + 1L)
        }
    }

    fun handleSharedText(text: String) {
        val normalized = text.trim()
        if (normalized.isBlank()) {
            return
        }

        val sharedUrl = Regex("""https?://\S+""").find(normalized)?.value?.trim()
        if (!sharedUrl.isNullOrBlank()) {
            openUrl(sharedUrl)
        } else {
            openCapturedText(text = normalized)
        }
    }

    // Return to the document that was open before the current one (opened
    // from History, a bookmark, To read, a share...). Reading position comes
    // back through the saved reading progress.
    fun openPreviousDocument(contentResolver: ContentResolver) {
        val target = _uiState.value.previousDocuments.lastOrNull() ?: return
        _uiState.update { it.copy(previousDocuments = it.previousDocuments.dropLast(1)) }
        pendingBackTargetSourceLabel = target.sourceLabel
        openSourceLabel(
            contentResolver = contentResolver,
            sourceLabel = target.sourceLabel,
            pendingBookmark = null,
            cachedMessage = app.getString(R.string.message_returned_to_document, target.title)
        )
    }

    fun openHistoryItem(contentResolver: ContentResolver, item: HistoryEntry) {
        openSourceLabel(
            contentResolver = contentResolver,
            sourceLabel = item.sourceLabel,
            pendingBookmark = null,
            cachedMessage = app.getString(R.string.message_opened_cached_paper)
        )
    }

    fun openBookmark(contentResolver: ContentResolver, bookmark: BookmarkEntry) {
        openSourceLabel(
            contentResolver = contentResolver,
            sourceLabel = bookmark.sourceLabel,
            pendingBookmark = bookmark,
            cachedMessage = app.getString(R.string.message_opened_bookmarked_location)
        )
    }

    fun openReadingListItem(contentResolver: ContentResolver, item: ReadingListEntry) {
        openSourceLabel(
            contentResolver = contentResolver,
            sourceLabel = item.sourceLabel,
            pendingBookmark = null,
            cachedMessage = app.getString(R.string.message_opened_reading_list_item)
        )
    }

    fun deleteHistoryItem(item: HistoryEntry) {
        val result = repository.deleteHistoryItem(item)
        _uiState.update {
            it.copy(
                history = result.history,
                bookmarks = result.bookmarks,
                snackbarMessage = app.getString(R.string.message_removed_from_history)
            )
        }
    }

    fun addBookmark(
        document: ReaderDocument,
        blockIndex: Int,
        charOffset: Int = 0,
        snippet: String? = null
    ) {
        val updated = repository.addBookmark(document, blockIndex, charOffset, snippet)
        _uiState.update {
            it.copy(
                bookmarks = updated,
                snackbarMessage = app.getString(R.string.message_bookmark_saved)
            )
        }
    }

    fun deleteBookmark(bookmark: BookmarkEntry) {
        val updated = repository.deleteBookmark(bookmark)
        _uiState.update {
            it.copy(
                bookmarks = updated,
                snackbarMessage = app.getString(R.string.message_bookmark_removed)
            )
        }
    }

    fun renameBookmark(bookmark: BookmarkEntry, label: String) {
        val normalizedLabel = label.replace(Regex("\\s+"), " ").trim().take(80).takeIf { it.isNotBlank() }
        val updated = repository.renameBookmark(bookmark, label)
        _uiState.update {
            it.copy(
                bookmarks = updated,
                snackbarMessage = if (normalizedLabel != null) {
                    app.getString(R.string.message_bookmark_label_saved)
                } else {
                    app.getString(R.string.message_bookmark_label_cleared)
                }
            )
        }
    }

    fun addDocumentToReadingList(document: ReaderDocument) {
        val alreadyPresent = uiState.value.readingList.any { it.sourceLabel == document.sourceLabel }
        val readingList = repository.addDocumentToReadingList(document)
        _uiState.update {
            it.copy(
                readingList = readingList,
                snackbarMessage = if (alreadyPresent) {
                    app.getString(R.string.message_reading_list_item_updated)
                } else {
                    app.getString(R.string.message_added_to_to_read)
                }
            )
        }
    }

    fun addHistoryItemToReadingList(item: HistoryEntry) {
        val alreadyPresent = uiState.value.readingList.any { it.sourceLabel == item.sourceLabel }
        val readingList = repository.addHistoryItemToReadingList(item)
        _uiState.update {
            it.copy(
                readingList = readingList,
                snackbarMessage = if (alreadyPresent) {
                    app.getString(R.string.message_reading_list_item_updated)
                } else {
                    app.getString(R.string.message_added_to_to_read)
                }
            )
        }
    }

    fun removeReadingListItem(item: ReadingListEntry) {
        val updated = repository.removeReadingListItem(item)
        _uiState.update {
            it.copy(
                readingList = updated,
                snackbarMessage = app.getString(R.string.message_removed_from_to_read)
            )
        }
    }

    fun setReadingListDone(item: ReadingListEntry, isDone: Boolean) {
        val updated = repository.setReadingListDone(item, isDone)
        _uiState.update {
            it.copy(
                readingList = updated,
                snackbarMessage = if (isDone) {
                    app.getString(R.string.message_marked_done)
                } else {
                    app.getString(R.string.message_marked_undone)
                }
            )
        }
    }

    fun clearPendingBookmark() {
        _uiState.update { it.copy(pendingBookmark = null) }
    }

    fun generateSummaryForCurrentDocument(forceRegenerate: Boolean = false) {
        val document = uiState.value.document ?: return
        viewModelScope.launch {
            val summaryStartedAtMs = System.currentTimeMillis()
            SummaryDiagnosticsStore.markPreparing()
            val resolvedSummaryModelId = resolveInstalledCleanupModel(
                installedInfos = cleanupModelRepository.listInstalledModelInfos(),
                preferredModelId = cleanupSettingsRepository.selectedModelId()
            )?.info?.modelId
            _uiState.update {
                it.copy(
                    isGeneratingSummary = true,
                    summaryDraftText = null,
                    summaryActiveModelStorageKey = resolvedSummaryModelId,
                    summaryConfiguredAccelerationMode = ReaderCleanupAccelerationMode.Cpu,
                    summaryExecutionBackendLabel = null,
                    summaryProgressLabel = app.getString(R.string.label_preparing_summary_model),
                    summaryProgressPercent = 5,
                    summaryProgressEtaSeconds = (SUMMARY_PROGRESS_ESTIMATE_MS / 1000L).toInt()
                )
            }
            val progressJob = launchSummaryProgressTicker()
            runCatching {
                SummaryDiagnosticsStore.markGenerating()
                _uiState.update {
                    it.copy(
                        summaryProgressLabel = app.getString(R.string.label_generating_summary),
                        summaryProgressPercent = 12,
                        summaryProgressEtaSeconds = (SUMMARY_PROGRESS_ESTIMATE_MS / 1000L).toInt()
                    )
                }
                val summarizedDocument = withContext(Dispatchers.Default) {
                    summaryPipeline.summarizeDocument(
                        document = document,
                        forceRegenerate = forceRegenerate,
                        onPrepared = { backendLabel ->
                            _uiState.update { state ->
                                if (!state.isGeneratingSummary) {
                                    state
                                } else {
                                    state.copy(
                                        summaryExecutionBackendLabel = backendLabel
                                            ?: state.summaryExecutionBackendLabel
                                    )
                                }
                            }
                        }
                    ) { partial ->
                        SummaryDiagnosticsStore.updateDraft(partial)
                        _uiState.update { state ->
                            if (!state.isGeneratingSummary) {
                                state
                            } else {
                                state.copy(summaryDraftText = partial)
                            }
                        }
                    }
                }
                val finalDocument = summarizedDocument.copy(
                    summary = summarizedDocument.summary?.copy(
                        generationDurationMs = (System.currentTimeMillis() - summaryStartedAtMs)
                            .coerceAtLeast(0L)
                    )
                )
                SummaryDiagnosticsStore.markSaving()
                _uiState.update {
                    it.copy(
                        summaryProgressLabel = app.getString(R.string.label_saving_summary),
                        summaryProgressPercent = 97,
                        summaryProgressEtaSeconds = 1
                    )
                }
                withContext(Dispatchers.IO) {
                    repository.saveDocumentCache(finalDocument)
                    // Only refresh "last opened" if the user is still on this
                    // document; otherwise the next launch would restore it.
                    if (_uiState.value.document?.sourceLabel == finalDocument.sourceLabel) {
                        repository.rememberLastOpened(finalDocument)
                    }
                }
                progressJob.cancel()
                SummaryDiagnosticsStore.clear()
                _uiState.update { state ->
                    state.copy(
                        isGeneratingSummary = false,
                        summaryDraftText = null,
                        summaryActiveModelStorageKey = null,
                        summaryConfiguredAccelerationMode = null,
                        summaryExecutionBackendLabel = null,
                        summaryProgressLabel = null,
                        summaryProgressPercent = null,
                        summaryProgressEtaSeconds = null,
                        document = if (state.document?.sourceLabel == document.sourceLabel) {
                            finalDocument
                        } else {
                            state.document
                        },
                        snackbarMessage = app.getString(R.string.message_summary_ready)
                    )
                }
            }.onFailure { error ->
                progressJob.cancel()
                SummaryDiagnosticsStore.clear()
                _uiState.update {
                    it.copy(
                        isGeneratingSummary = false,
                        summaryActiveModelStorageKey = null,
                        summaryConfiguredAccelerationMode = null,
                        summaryExecutionBackendLabel = null,
                        summaryProgressLabel = null,
                        summaryProgressPercent = null,
                        summaryProgressEtaSeconds = null,
                        snackbarMessage = error.message ?: app.getString(R.string.error_summary_unavailable)
                    )
                }
            }
        }
    }

    fun saveReadingProgress(sourceLabel: String, blockIndex: Int, scrollOffset: Int) {
        repository.saveReadingProgress(sourceLabel, blockIndex, scrollOffset)
    }

    fun readingProgressFor(sourceLabel: String): ReadingProgress? {
        return repository.readingProgressFor(sourceLabel)
    }

    fun cacheSummary(): CacheSummary {
        return repository.cacheSummary()
    }

    fun clearDocumentCache() {
        val result = repository.clearDocumentCache()
        _uiState.update {
            it.copy(
                snackbarMessage = if (result.removedFileCount > 0) {
                    app.getString(
                        R.string.message_cache_cleared,
                        result.removedFileCount,
                        Formatter.formatFileSize(app, result.freedBytes)
                    )
                } else {
                    app.getString(R.string.message_cache_already_empty)
                }
            )
        }
    }

    fun openUrl(
        url: String,
        browserFallbackCapture: BrowserOpenFallbackCapture? = null
    ) {
        val trimmed = url.trim()
        // "example.com/article" typed without a scheme is an https URL.
        val normalized = if (BARE_DOMAIN_URL_REGEX.matches(trimmed)) "https://$trimmed" else trimmed
        if (normalized.isBlank()) {
            val message = app.getString(R.string.error_paste_url_first)
            _uiState.update {
                it.copy(
                    // An error card above an open document shifts every reader
                    // index; with a document on screen the snackbar is enough.
                    errorMessage = if (it.document == null) message else null,
                    snackbarMessage = message
                )
            }
            return
        }

        val scheme = runCatching { Uri.parse(normalized).scheme?.lowercase(Locale.US) }.getOrNull()
        if (scheme != "http" && scheme != "https") {
            val message = app.getString(R.string.error_only_http_https_urls)
            _uiState.update {
                it.copy(
                    errorMessage = if (it.document == null) message else null,
                    snackbarMessage = message
                )
            }
            return
        }

        val generation = beginDocumentOpen()
        requestOpenReaderScreen()
        viewModelScope.launch {
            var cachedRemoteDocument: ReaderDocument? = null
            runCatching {
                cachedRemoteDocument = withContext(Dispatchers.IO) {
                    repository.loadPreferredCachedDocumentForRemoteOpen(normalized)
                }
                // A truncated cached copy (first-screen capture stub) must not
                // short-circuit the open: re-extract instead, and keep the stub
                // only for the offline failure path below.
                val freshCachedDocument = cachedRemoteDocument
                if (freshCachedDocument != null && !isLikelyTruncatedWebDocument(freshCachedDocument)) {
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    val history = persistOpenedDocument(freshCachedDocument)
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    _uiState.update {
                        it.copy(
                            urlInput = normalized,
                            isLoading = false,
                            loadingMessage = "",
                            document = freshCachedDocument,
                            pendingBookmark = null,
                            errorMessage = null,
                            snackbarMessage = app.getString(R.string.message_opened_cached_paper),
                            history = history
                        )
                    }
                    maybeStartBackgroundCleanup(freshCachedDocument)
                    return@runCatching
                }

                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                _uiState.update {
                    it.copy(
                        urlInput = normalized,
                        isLoading = true,
                        loadingMessage = app.getString(R.string.loading_fetching_document),
                        errorMessage = null,
                        document = null
                    )
                }

                // The loader's per-stage timeouts do not bound the total wall
                // clock (a drip-feeding server resets the per-read timeout
                // indefinitely). The budget converts any stall into the normal
                // failure ladder below; runInterruptible lets the latch-based
                // WebView stage unblock at the deadline instead of leaking.
                val remoteOpenBudgetMs = remoteOpenBudgetMillisForHeuristics(browserFallbackCapture)
                val document = withTimeoutOrNull(remoteOpenBudgetMs) {
                    runInterruptible(Dispatchers.IO) {
                        documentLoader.loadFromUrl(normalized)
                    }
                } ?: run {
                    Log.w(
                        OPEN_URL_LOG_TAG,
                        "Remote open for $normalized exceeded ${remoteOpenBudgetMs}ms budget"
                    )
                    error(app.getString(R.string.error_remote_open_timed_out))
                }
                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                if (shouldPreferBrowserFallbackDocument(document, browserFallbackCapture)) {
                    val fallbackCapture = requireNotNull(browserFallbackCapture)
                    Log.w(
                        OPEN_URL_LOG_TAG,
                        "Remote open for $normalized returned a weak document; using browser snapshot fallback (${fallbackCapture.text.length} chars)"
                    )
                    val fallbackDocument = withContext(Dispatchers.Default) {
                        documentLoader.loadFromPlainText(
                            text = fallbackCapture.text,
                            title = fallbackCapture.title,
                            sourceLabel = fallbackCapture.sourceLabel
                        )
                    }
                    withContext(Dispatchers.IO) {
                        repository.saveDocumentCache(fallbackDocument)
                    }
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    val history = persistOpenedDocument(fallbackDocument)
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    _uiState.update {
                        it.copy(
                            urlInput = normalized,
                            isLoading = false,
                            loadingMessage = "",
                            document = fallbackDocument,
                            errorMessage = null,
                            snackbarMessage = app.getString(R.string.message_opened_browser_snapshot_fallback),
                            history = history
                        )
                    }
                    maybeStartBackgroundCleanup(fallbackDocument)
                    return@runCatching
                }
                withContext(Dispatchers.IO) {
                    repository.saveDocumentCache(document)
                }
                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                val history = persistOpenedDocument(document)

                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadingMessage = "",
                        document = document,
                        errorMessage = null,
                        snackbarMessage = app.getString(R.string.message_document_converted_on_device),
                        history = history
                    )
                }
                maybeStartBackgroundCleanup(document)
            }.onFailure { error ->
                if (!isCurrentOpen(generation)) {
                    Log.i(OPEN_URL_LOG_TAG, "Discarding stale open failure for $normalized")
                    return@onFailure
                }
                val fallbackCapture = browserFallbackCapture
                if (fallbackCapture != null) {
                    Log.w(
                        OPEN_URL_LOG_TAG,
                        "Remote open failed for $normalized; using browser snapshot fallback (${fallbackCapture.text.length} chars)",
                        error
                    )
                    runCatching {
                        val fallbackDocument = withContext(Dispatchers.Default) {
                            documentLoader.loadFromPlainText(
                                text = fallbackCapture.text,
                                title = fallbackCapture.title,
                                sourceLabel = fallbackCapture.sourceLabel
                            )
                        }
                        withContext(Dispatchers.IO) {
                            repository.saveDocumentCache(fallbackDocument)
                        }
                        if (!isCurrentOpen(generation)) {
                            return@runCatching
                        }
                        val history = persistOpenedDocument(fallbackDocument)

                        if (!isCurrentOpen(generation)) {
                            return@runCatching
                        }
                        _uiState.update {
                            it.copy(
                                urlInput = normalized,
                                isLoading = false,
                                loadingMessage = "",
                                document = fallbackDocument,
                                errorMessage = null,
                                snackbarMessage = app.getString(R.string.message_opened_browser_snapshot_fallback),
                                history = history
                            )
                        }
                        maybeStartBackgroundCleanup(fallbackDocument)
                    }.onFailure { fallbackError ->
                        Log.e(
                            OPEN_URL_LOG_TAG,
                            "Browser snapshot fallback also failed for $normalized",
                            fallbackError
                        )
                        if (!isCurrentOpen(generation)) {
                            return@onFailure
                        }
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                loadingMessage = "",
                                errorMessage = fallbackError.message ?: error.message
                                ?: app.getString(R.string.error_unable_to_open_url),
                                snackbarMessage = fallbackError.message ?: error.message
                                ?: app.getString(R.string.error_unable_to_open_url)
                            )
                        }
                    }
                } else {
                    Log.e(OPEN_URL_LOG_TAG, "Remote open failed for $normalized with no browser fallback", error)
                    // Offline / hard-failure last resort: a truncated cached copy
                    // is still better than an error screen.
                    val staleCachedDocument = cachedRemoteDocument
                    if (staleCachedDocument != null) {
                        val history = persistOpenedDocument(staleCachedDocument)
                        if (!isCurrentOpen(generation)) {
                            return@onFailure
                        }
                        _uiState.update {
                            it.copy(
                                urlInput = normalized,
                                isLoading = false,
                                loadingMessage = "",
                                document = staleCachedDocument,
                                errorMessage = null,
                                snackbarMessage = app.getString(R.string.message_opened_cached_paper),
                                history = history
                            )
                        }
                        maybeStartBackgroundCleanup(staleCachedDocument)
                    } else {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                loadingMessage = "",
                                errorMessage = error.message ?: app.getString(R.string.error_unable_to_open_url),
                                snackbarMessage = error.message ?: app.getString(R.string.error_unable_to_open_url)
                            )
                        }
                    }
                }
            }
        }
    }

    fun openUri(contentResolver: ContentResolver, uri: Uri) {
        val generation = beginDocumentOpen()
        requestOpenReaderScreen()
        viewModelScope.launch {
            runCatching {
                if (uri.scheme.equals("content", ignoreCase = true)) {
                    runCatching {
                        contentResolver.takePersistableUriPermission(uri, IntentFlags.readOnly)
                    }
                }
                val cachedUriDocument = withContext(Dispatchers.IO) {
                    repository.loadUsableCachedDocumentForSource(uri.toString())
                }
                if (cachedUriDocument != null) {
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    val history = persistOpenedDocument(cachedUriDocument)
                    if (!isCurrentOpen(generation)) {
                        return@runCatching
                    }
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            loadingMessage = "",
                            document = cachedUriDocument,
                            pendingBookmark = null,
                            errorMessage = null,
                            snackbarMessage = app.getString(R.string.message_opened_cached_paper),
                            history = history
                        )
                    }
                    maybeStartBackgroundCleanup(cachedUriDocument)
                    return@runCatching
                }

                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        loadingMessage = app.getString(R.string.loading_reading_local_pdf),
                        errorMessage = null,
                        document = null
                    )
                }

                val document = withContext(Dispatchers.IO) {
                    documentLoader.loadFromUri(contentResolver, uri)
                }
                withContext(Dispatchers.IO) {
                    repository.saveDocumentCache(document)
                }
                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                val history = persistOpenedDocument(document)

                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadingMessage = "",
                        document = document,
                        errorMessage = null,
                        snackbarMessage = app.getString(R.string.message_local_pdf_converted_on_device),
                        history = history
                    )
                }
                maybeStartBackgroundCleanup(document)
            }.onFailure { error ->
                if (!isCurrentOpen(generation)) {
                    return@onFailure
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadingMessage = "",
                        errorMessage = error.message ?: app.getString(R.string.error_unable_to_read_pdf),
                        snackbarMessage = error.message ?: app.getString(R.string.error_unable_to_read_pdf)
                    )
                }
            }
        }
    }

    fun openCapturedText(
        text: String,
        title: String? = null,
        sourceLabel: String? = null
    ) {
        val normalizedText = text.trim()
        if (normalizedText.isBlank()) {
            val message = app.getString(R.string.error_no_captured_text)
            _uiState.update {
                it.copy(
                    errorMessage = message,
                    snackbarMessage = message
                )
            }
            return
        }

        val generation = beginDocumentOpen()
        requestOpenReaderScreen()
        viewModelScope.launch {
            runCatching {
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        loadingMessage = app.getString(R.string.loading_opening_captured_text),
                        errorMessage = null,
                        document = null
                    )
                }

                val document = withContext(Dispatchers.IO) {
                    documentLoader.loadFromPlainText(
                        text = normalizedText,
                        title = title,
                        sourceLabel = sourceLabel
                    )
                }
                withContext(Dispatchers.IO) {
                    repository.saveDocumentCache(document)
                }
                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                val history = persistOpenedDocument(document)

                if (!isCurrentOpen(generation)) {
                    return@runCatching
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadingMessage = "",
                        document = document,
                        errorMessage = null,
                        // The document appearing is its own confirmation; no snackbar.
                        snackbarMessage = null,
                        history = history
                    )
                }
                maybeStartBackgroundCleanup(document)
            }.onFailure { error ->
                if (!isCurrentOpen(generation)) {
                    return@onFailure
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadingMessage = "",
                        errorMessage = error.message ?: app.getString(R.string.error_no_captured_text),
                        snackbarMessage = error.message ?: app.getString(R.string.error_no_captured_text)
                    )
                }
            }
        }
    }

    private fun openSourceLabel(
        contentResolver: ContentResolver,
        sourceLabel: String,
        pendingBookmark: BookmarkEntry?,
        cachedMessage: String
    ) {
        val generation = beginDocumentOpen()
        viewModelScope.launch {
            val cachedDocument = withContext(Dispatchers.IO) {
                repository.loadUsableCachedDocumentForSource(sourceLabel)
            }
            if (!isCurrentOpen(generation)) {
                return@launch
            }
            val reFetchable = sourceLabel.startsWith("http://") || sourceLabel.startsWith("https://")
            if (cachedDocument != null && !(reFetchable && isLikelyTruncatedWebDocument(cachedDocument))) {
                val history = persistOpenedDocument(cachedDocument)
                if (!isCurrentOpen(generation)) {
                    return@launch
                }
                requestOpenReaderScreen()
                _uiState.update {
                    it.copy(
                        // A superseded network open returns without touching
                        // state, so this open must clear its spinner.
                        isLoading = false,
                        loadingMessage = "",
                        document = cachedDocument,
                        pendingBookmark = pendingBookmark,
                        errorMessage = null,
                        snackbarMessage = cachedMessage,
                        history = history
                    )
                }
                maybeStartBackgroundCleanup(cachedDocument)
                return@launch
            }
            openUncachedSourceLabel(contentResolver, sourceLabel, pendingBookmark)
        }
    }

    private fun openUncachedSourceLabel(
        contentResolver: ContentResolver,
        sourceLabel: String,
        pendingBookmark: BookmarkEntry?
    ) {
        _uiState.update { it.copy(pendingBookmark = pendingBookmark) }
        if (sourceLabel.startsWith("http://") || sourceLabel.startsWith("https://")) {
            openUrl(sourceLabel)
        } else if (ReaderAccessibilityIntents.isCapturedTextSourceLabel(sourceLabel)) {
            val message = app.getString(R.string.error_captured_text_not_cached)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    loadingMessage = "",
                    pendingBookmark = null,
                    errorMessage = message,
                    snackbarMessage = message
                )
            }
        } else {
            openUri(contentResolver, Uri.parse(sourceLabel))
        }
    }

    private fun maybeStartBackgroundCleanup(document: ReaderDocument) {
        viewModelScope.launch {
            val cleanedDocument = withContext(Dispatchers.Default) {
                cleanupPipeline.cleanDocumentIfEligible(document) { partialDocument ->
                    _uiState.update { state ->
                        if (state.document?.sourceLabel == document.sourceLabel) {
                            state.copy(document = partialDocument)
                        } else {
                            state
                        }
                    }
                }
            }
            if (cleanedDocument == document) {
                return@launch
            }

            withContext(Dispatchers.IO) {
                repository.saveDocumentCache(cleanedDocument)
                if (_uiState.value.document?.sourceLabel == cleanedDocument.sourceLabel) {
                    repository.rememberLastOpened(cleanedDocument)
                }
            }

            _uiState.update { state ->
                if (state.document?.sourceLabel == document.sourceLabel) {
                    state.copy(document = cleanedDocument)
                } else {
                    state
                }
            }
        }
    }

    private fun launchSummaryProgressTicker() = viewModelScope.launch {
        val startTimeMs = System.currentTimeMillis()
        while (true) {
            val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
            val progressPercent = estimatedSummaryProgressPercent(elapsedMs)
            val etaSeconds = ((SUMMARY_PROGRESS_ESTIMATE_MS - elapsedMs).coerceAtLeast(0L) / 1000L)
                .toInt()
                .coerceAtLeast(1)
            _uiState.update { state ->
                if (!state.isGeneratingSummary) {
                    state
                } else {
                    state.copy(
                        summaryProgressPercent = maxOf(state.summaryProgressPercent ?: 0, progressPercent),
                        summaryProgressEtaSeconds = if ((state.summaryProgressPercent ?: progressPercent) >= 97) {
                            1
                        } else {
                            etaSeconds
                        }
                    )
                }
            }
            delay(400L)
        }
    }

    private fun estimatedSummaryProgressPercent(elapsedMs: Long): Int {
        val boundedElapsedMs = elapsedMs.coerceAtLeast(0L)
        val fraction = when {
            boundedElapsedMs <= SUMMARY_PREPARING_PHASE_MS -> {
                0.05f + (boundedElapsedMs.toFloat() / SUMMARY_PREPARING_PHASE_MS.toFloat()) * 0.15f
            }

            else -> {
                val generationWindowMs = (SUMMARY_PROGRESS_ESTIMATE_MS - SUMMARY_PREPARING_PHASE_MS).coerceAtLeast(1L)
                val generationElapsedMs = (boundedElapsedMs - SUMMARY_PREPARING_PHASE_MS)
                    .coerceIn(0L, generationWindowMs)
                0.20f + (generationElapsedMs.toFloat() / generationWindowMs.toFloat()) * 0.72f
            }
        }
        return (fraction * 100f).roundToInt().coerceIn(5, 92)
    }
}
