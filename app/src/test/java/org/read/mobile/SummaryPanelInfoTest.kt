package org.read.mobile

import org.junit.Assert.*
import org.junit.Test

class SummaryPanelInfoTest {
    private val a = model("gemma-3n-E2B-it-int4.litertlm")
    private val b = model("qwen2.5-1.5b.litertlm")
    private val saved = ReaderSummary(a.modelId, 1, "CPU", 1200, "source", "Key points")
    private fun model(file: String) = InstalledCleanupModelInfo(file, file, "content://models/$file",
        sizeBytes = 100, lastModified = 1)


    @Test fun compactSourceRetainsExactDestinationWithoutInventingALink() {
        val url = "https://www.example.org/story?share=abc#section"
        assertEquals(SummarySourceLink("example.org", url), summarySourceLink(url))
        for (source in listOf("", "capture://text", "content://documents/11", "https:/bad")) {
            assertNull(summarySourceLink(source))
        }
    }

    @Test fun savedNextAndActiveModelsRemainDistinct() {
        val models = listOf(a, b)
        val idle = summaryModelLabels(models, b.modelId, saved, false, a.modelId, "CPU")
        assertTrue(idle.saved!!.endsWith("CPU"))
        assertTrue(idle.next!!.contains(discoverCleanupModel(b)!!.displayName))
        val running = summaryModelLabels(models, a.modelId, saved, true, b.modelId, "GPU")
        assertEquals(discoverCleanupModel(b)!!.displayName + " \u00b7 GPU", running.next)
        assertEquals(idle.saved, running.saved)
        val removed = summaryModelLabels(emptyList(), null, saved.copy(executionBackendLabel = null), false, null, "GPU")
        assertNull(removed.next)
        assertFalse(removed.saved!!.contains("GPU"))
        assertTrue(summaryModelLabels(models, a.modelId, null, false, null, "GPU").next!!.endsWith("CPU"))
    }

    @Test fun missingModelDoesNotBlockSavedSummaryOrTriggerGenerationOnShow() {
        assertEquals(SummaryAction.Show, summaryAction(false, true, false, false))
        assertEquals(SummaryAction.ChooseModel, summaryAction(true, true, false, false))
        assertEquals(SummaryAction.ChooseModel, summaryAction(false, false, false, false))
        assertEquals(SummaryAction.Generate, summaryAction(false, false, false, true))
        assertEquals(SummaryAction.Refresh, summaryAction(true, true, false, true))
        assertEquals(SummaryAction.Generating, summaryAction(false, true, true, true))
    }
}
