package org.read.mobile

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderStorageRepositoryCorruptEntryTest {

    @Test
    fun loadInitialState_skipsCorruptHistoryEntryAndKeepsRest() {
        val application = freshApplication()
        val items = JSONArray()
            .put(
                JSONObject()
                    .put("title", "Good entry")
                    .put("sourceLabel", "https://example.com/good")
                    .put("openedAt", 1_000L)
            )
            .put(JSONObject().put("title", "Missing sourceLabel and openedAt"))
            .put(
                JSONObject()
                    .put("title", "Bad kind still parses")
                    .put("kind", "NOT_A_REAL_KIND")
                    .put("sourceLabel", "https://example.com/bad-kind")
                    .put("openedAt", 2_000L)
            )
        application.getSharedPreferences("pdf_reader_history", Application.MODE_PRIVATE)
            .edit()
            .putString("items", items.toString())
            .commit()

        val history = ReaderStorageRepository(application).loadInitialState().history

        assertEquals(
            listOf("Bad kind still parses", "Good entry"),
            history.map { it.title }.sorted()
        )
    }

    @Test
    fun loadInitialState_skipsCorruptBookmarkEntryAndKeepsRest() {
        val application = freshApplication()
        val items = JSONArray()
            .put(
                JSONObject()
                    .put("documentTitle", "Doc")
                    .put("sourceLabel", "https://example.com/doc")
                    .put("blockIndex", 3)
                    .put("snippet", "A snippet")
                    .put("createdAt", 1_000L)
            )
            .put(JSONObject().put("documentTitle", "No sourceLabel or createdAt"))
        application.getSharedPreferences("pdf_reader_bookmarks", Application.MODE_PRIVATE)
            .edit()
            .putString("items", items.toString())
            .commit()

        val bookmarks = ReaderStorageRepository(application).loadInitialState().bookmarks

        assertEquals(1, bookmarks.size)
        assertEquals("https://example.com/doc", bookmarks.first().sourceLabel)
    }

    @Test
    fun loadInitialState_skipsCorruptReadingListEntryAndKeepsRest() {
        val application = freshApplication()
        val items = JSONArray()
            .put(JSONObject().put("summary", "no title or sourceLabel"))
            .put(
                JSONObject()
                    .put("title", "Keep me")
                    .put("sourceLabel", "https://example.com/keep")
                    .put("addedAt", 1_000L)
            )
        application.getSharedPreferences("pdf_reader_reading_list", Application.MODE_PRIVATE)
            .edit()
            .putString("items", items.toString())
            .commit()

        val readingList = ReaderStorageRepository(application).loadInitialState().readingList

        assertEquals(1, readingList.size)
        assertEquals("Keep me", readingList.first().title)
    }

    @Test
    fun loadInitialState_returnsEmptyListsWhenPayloadIsNotJson() {
        val application = freshApplication()
        listOf("pdf_reader_history", "pdf_reader_bookmarks", "pdf_reader_reading_list").forEach { name ->
            application.getSharedPreferences(name, Application.MODE_PRIVATE)
                .edit()
                .putString("items", "not json at all")
                .commit()
        }

        val state = ReaderStorageRepository(application).loadInitialState()

        assertTrue(state.history.isEmpty())
        assertTrue(state.bookmarks.isEmpty())
        assertTrue(state.readingList.isEmpty())
    }

    private fun freshApplication(): Application {
        val application = RuntimeEnvironment.getApplication() as Application
        listOf(
            "pdf_reader_history",
            "pdf_reader_bookmarks",
            "pdf_reader_reading_list",
            "pdf_reader_progress"
        ).forEach { name ->
            application.getSharedPreferences(name, Application.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
        application.filesDir.resolve("document_cache").deleteRecursively()
        return application
    }
}
