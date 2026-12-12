package org.read.mobile

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Bumped whenever something outside the view model (the "Play later" capture)
// changes the "To read" list, so an open Read! screen reloads it.
object ReadingListChanges {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.update { it + 1L }
    }
}

// "Play later" from the accessibility-button menu: build the document in the
// background, cache it and add it to "To read" without bringing Read! to the
// front. Mirrors the open pipeline's choice between the network extraction
// and the browser snapshot, so paywalled pages keep the text the user saw.
internal object ReaderSaveForLater {
    private const val LOG_TAG = "ReadSaveForLater"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun saveUrl(
        context: Context,
        url: String,
        fallbackCapture: BrowserOpenFallbackCapture?,
        onDone: (ReaderDocument?) -> Unit
    ) {
        val app = context.applicationContext as Application
        scope.launch {
            val document = runCatching { loadUrlDocument(app, url, fallbackCapture) }
                .onFailure { Log.w(LOG_TAG, "Could not build $url for later", it) }
                .getOrNull()
            finish(app, document, onDone)
        }
    }

    fun saveText(
        context: Context,
        text: String,
        title: String?,
        sourceLabel: String?,
        links: List<ReaderLink> = emptyList(),
        onDone: (ReaderDocument?) -> Unit
    ) {
        val app = context.applicationContext as Application
        scope.launch {
            val document = runCatching {
                ReaderDocumentLoader(app).loadFromPlainText(text, title, sourceLabel, links)
            }.onFailure { Log.w(LOG_TAG, "Could not build captured text for later", it) }
                .getOrNull()
            finish(app, document, onDone)
        }
    }

    private suspend fun loadUrlDocument(
        app: Application,
        url: String,
        fallbackCapture: BrowserOpenFallbackCapture?
    ): ReaderDocument? {
        val repository = ReaderStorageRepository(app)
        repository.loadPreferredCachedDocumentForRemoteOpen(url)
            ?.takeIf { !isLikelyTruncatedWebDocument(it) }
            ?.let { return it }

        val loader = ReaderDocumentLoader(app)
        val fetched = runCatching {
            withTimeoutOrNull(remoteOpenBudgetMillisForHeuristics(fallbackCapture)) {
                runInterruptible(Dispatchers.IO) { loader.loadFromUrl(url) }
            }
        }.onFailure { Log.w(LOG_TAG, "Fetch failed for $url; trying the browser snapshot", it) }
            .getOrNull()

        if (fetched != null && !shouldPreferBrowserFallbackDocument(fetched, fallbackCapture)) {
            return fetched
        }
        return fallbackCapture?.let {
            loader.loadFromPlainText(it.text, it.title, it.sourceLabel, it.links)
        } ?: fetched
    }

    private suspend fun finish(
        app: Application,
        document: ReaderDocument?,
        onDone: (ReaderDocument?) -> Unit
    ) {
        val saved = document?.takeIf { it.displayBlocks.isNotEmpty() }?.let { readable ->
            runCatching {
                val repository = ReaderStorageRepository(app)
                val saved = repository.saveDocumentCache(readable)
                repository.addDocumentToReadingList(saved)
                saved
            }.onFailure { Log.w(LOG_TAG, "Could not store ${readable.sourceLabel}", it) }
                .getOrNull()
        }
        if (saved != null) {
            ReadingListChanges.notifyChanged()
        }
        withContext(Dispatchers.Main) { onDone(saved) }
    }
}
