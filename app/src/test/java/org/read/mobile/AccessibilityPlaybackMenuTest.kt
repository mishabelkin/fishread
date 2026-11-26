package org.read.mobile

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.MotionEvent
import android.view.inspector.WindowInspector
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccessibilityPlaybackMenuTest {
    @Test
    fun switchThenImmediateFishTapReturnsTheTaskWithoutTouchingPlayback() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(ReadAccessibilityService::class.java).create().get()
        val reader = object : Activity() {
            var backgroundCalls = 0
            override fun moveTaskToBack(nonRoot: Boolean): Boolean {
                backgroundCalls++
                return true
            }
        }
        ReaderPlaybackStore.loadDocument("article-a", "Article A", listOf(
            ReaderBlock(ReaderBlockType.Paragraph, "A first sentence. A second sentence.")
        ))
        ReaderPlaybackStore.setCurrentSegmentIndex(1)
        ReaderPlaybackStore.setPlaying(true)
        val before = ReaderPlaybackStore.uiState.value
        try {
            service.onAccessibilityButtonTapped()
            val matches = ArrayList<View>()
            WindowInspector.getGlobalWindowViews().forEach {
                it.findViewsWithText(matches, context.getString(R.string.accessibility_menu_switch_to_app), View.FIND_VIEWS_WITH_TEXT)
            }
            assertTrue(matches.single().performClick())
            val launch = shadowOf(context).nextStartedActivity
            assertEquals(MainActivity::class.java.name, launch.component?.className)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, launch.flags)
            assertNull(launch.action)
            ForegroundReaderTask.setTop(reader, true)
            // No clock advance and no Fish accessibility root available yet.
            service.onAccessibilityButtonTapped()
            assertEquals(1, reader.backgroundCalls)
            assertNull(shadowOf(context).nextStartedActivity)
            assertEquals(before, ReaderPlaybackStore.uiState.value)
            ForegroundReaderTask.setTop(reader, false)
            assertFalse(ForegroundReaderTask.moveToBack())
        } finally {
            ForegroundReaderTask.setTop(reader, false)
            ReaderPlaybackStore.setPlaying(false)
            service.onDestroy()
        }
    }

    @Test
    fun outsideDismissalStillSuppressesTheDuplicateShortcutCallbackOnce() {
        val menu = AccessibilityPlaybackMenu(
            RuntimeEnvironment.getApplication(), Handler(Looper.getMainLooper()), {}, {}, {}
        )
        try {
            menu.show()
            val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
            try {
                WindowInspector.getGlobalWindowViews().single().dispatchTouchEvent(touch)
            } finally {
                touch.recycle()
            }
            assertFalse(menu.isShowing)
            assertTrue(menu.consumeRecentOutsideDismissal())
            assertFalse(menu.consumeRecentOutsideDismissal())
        } finally {
            menu.dismiss()
        }
    }

    @Test
    fun eachMenuActionDismissesAndOnlyRunsItsOwnCallback() {
        val context = RuntimeEnvironment.getApplication()
        val calls = mutableListOf<Int>()
        val now = R.string.accessibility_menu_play_now
        val later = R.string.accessibility_menu_play_later
        val switch = R.string.accessibility_menu_switch_to_app
        val menu = AccessibilityPlaybackMenu(
            context, Handler(Looper.getMainLooper()),
            onPlayNow = { calls += now },
            onPlayLater = { calls += later },
            onSwitchToApp = { calls += switch }
        )
        try {
            for (action in listOf(switch, now, later)) {
                menu.show()
                assertTrue(menu.isShowing)
                val matches = ArrayList<View>()
                WindowInspector.getGlobalWindowViews().forEach {
                    it.findViewsWithText(matches, context.getString(action), View.FIND_VIEWS_WITH_TEXT)
                }
                assertEquals(context.getString(action), 1, matches.size)
                assertTrue(matches.single().performClick())
                assertEquals(listOf(action), calls)
                assertFalse(menu.isShowing)
                // WindowManager detaches a dismissed window on the UI loop.
                shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                calls.clear()
            }
        } finally {
            menu.dismiss()
        }
    }
}
