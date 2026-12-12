package org.read.mobile

import android.Manifest
import android.os.Looper
import android.view.ViewGroup
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainActivityStartupTest {
    @Test fun readerComposesOnColdStartAndWithExistingPlaybackState() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        fun checkFirstFrame() {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            val content = controller.get().findViewById<ViewGroup>(android.R.id.content)
            assertTrue(content.getChildAt(0).isLaidOut)
        }
        try {
            checkFirstFrame()
            ReaderPlaybackStore.loadDocument("startup-test", "Test article", listOf(
                ReaderBlock(ReaderBlockType.Paragraph, "A previously opened article.")
            ))
            controller.recreate()
            checkFirstFrame()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
