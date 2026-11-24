package org.read.mobile

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryPresentationTest {
    private val zone = ZoneId.of("America/New_York")
    private fun at(day: Int, hour: Int): Long =
        LocalDateTime.of(2026, 11, day, hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun bucketsByCalendarDayNotBy24Hours() {
        val now = at(18, 9)
        assertEquals(HistoryDateBucket.TODAY, historyDateBucketForHeuristics(at(18, 0), now, zone))
        // 10 hours ago but on the previous calendar day.
        assertEquals(HistoryDateBucket.YESTERDAY, historyDateBucketForHeuristics(at(17, 23), now, zone))
        assertEquals(HistoryDateBucket.THIS_WEEK, historyDateBucketForHeuristics(at(13, 12), now, zone))
        assertEquals(HistoryDateBucket.EARLIER, historyDateBucketForHeuristics(at(11, 12), now, zone))
    }

    @Test
    fun futureTimestampsCountAsToday() {
        val now = at(18, 9)
        assertEquals(HistoryDateBucket.TODAY, historyDateBucketForHeuristics(at(18, 12), now, zone))
    }

    @Test
    fun hostDropsWwwAndMobilePrefixes() {
        assertEquals("nytimes.com", historySourceHostForHeuristics("https://www.nytimes.com/2026/11/a.html"))
        assertEquals("theguardian.com", historySourceHostForHeuristics("https://m.theguardian.com/x"))
        assertEquals("arxiv.org", historySourceHostForHeuristics("http://arxiv.org/abs/1"))
    }

    @Test
    fun urlShapedTitlesAreDetectedButHeadlinesAreNot() {
        org.junit.Assert.assertTrue(looksLikeUrlTitle("news.google.com/read/CBMihAFBVV95cUxOW"))
        org.junit.Assert.assertTrue(looksLikeUrlTitle("https://example.com/a"))
        org.junit.Assert.assertFalse(looksLikeUrlTitle("Trump's Trip to Asia: Live Updates"))
        org.junit.Assert.assertFalse(looksLikeUrlTitle("Node.js"))
    }

    @Test
    fun noHostForLocalFilesOrCapturedText() {
        assertNull(historySourceHostForHeuristics("content://com.android.providers/document/12"))
        assertNull(historySourceHostForHeuristics("read-capture://some-title/123"))
    }
}
