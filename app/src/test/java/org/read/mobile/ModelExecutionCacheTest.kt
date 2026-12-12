package org.read.mobile

import android.net.Uri
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelExecutionCacheTest {
    @get:Rule val shared = TemporaryFolder()
    private val repository = LocalCleanupModelRepository(RuntimeEnvironment.getApplication())
    private fun info(source: File, modified: Long) = InstalledCleanupModelInfo(
        "shared-model", source.name, Uri.fromFile(source).toString(), sizeBytes = source.length(), lastModified = modified)

    @Test fun replacesStalePrivateCopyAndClearsOnlyTheCache() = runBlocking {
        val source = shared.newFile("example.task").apply { writeText("first") }
        val old = repository.ensureExecutionFile(info(source, 1))
        assertEquals("first", old.readText())
        source.writeText("other") // Same byte length: size alone cannot identify this revision.
        val fresh = repository.ensureExecutionFile(info(source, 2))
        assertEquals("other", fresh.readText())
        assertFalse(old.exists())
        assertEquals(1, repository.clearExecutionCache())
        assertFalse(fresh.exists())
        assertEquals("other", source.readText())
        assertEquals(0, repository.clearExecutionCache())
    }

    @Test fun incompleteCopyLeavesNoUsableOrPartialCacheEntry() {
        val source = shared.newFile("example.task").apply { writeText("short") }
        val input = info(source, 1)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.ensureExecutionFile(input.copy(sizeBytes = input.sizeBytes + 1)) }
        }
        assertEquals(0, repository.executionCacheFileCount())
        assertEquals("short", source.readText())
        assertEquals("short", runBlocking { repository.ensureExecutionFile(input) }.readText())
    }
}
