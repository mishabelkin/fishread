package org.read.mobile

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareEntryActivityTest {
    private fun forwarded(share: Intent): Intent {
        val controller = Robolectric.buildActivity(ShareEntryActivity::class.java, share).create()
        try {
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            val shadow = shadowOf(activity)
            val next = requireNotNull(shadow.nextStartedActivity)
            assertNull("A share must open only one reader", shadow.nextStartedActivity)
            assertEquals(MainActivity::class.java.name, next.component?.className)
            assertEquals(Intent.ACTION_SEND, next.action)
            return next
        } finally {
            controller.destroy()
        }
    }

    @Test fun sharedPdfRetainsTheAttachmentAndItsReadGrant() {
        val uri = Uri.parse("content://documents.test/attachment/43")
        val next = forwarded(Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("attachment", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        assertEquals("application/pdf", next.type)
        assertEquals(uri, next.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, next.clipData?.getItemAt(0)?.uri)
        assertTrue(next.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun sharedWebLinkKeepsTheFullUrlIncludingItsAccessQuery() {
        val link = "https://example.org/article?share=example%2Bkey#section"
        val next = forwarded(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link))
        assertEquals("text/plain", next.type)
        assertEquals(link, next.getStringExtra(Intent.EXTRA_TEXT))
    }
}
