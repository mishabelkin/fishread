package org.read.mobile

import android.app.Activity
import android.content.Intent
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.MotionEvent
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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
    private fun captureRoot() = AccessibilityNodeInfo.obtain().apply {
        packageName = "org.example.reader"
        className = "android.widget.TextView"
        isVisibleToUser = true
        setBoundsInScreen(Rect(0, 100, 720, 360))
        text = "An ordinary screen that was selected accidentally has a paragraph of visible text. " +
            "It should not become a saved document or start reading after the user cancels."
    }

    @Test fun cancelButtonDiscardsCaptureAndTheNextTapStillWorks() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(ReadAccessibilityService::class.java).create().get()
        val main = shadowOf(Looper.getMainLooper())
        service.captureActiveWindowIntoRead(CaptureMode.PLAY_NOW, captureRoot())
        val matches = ArrayList<View>()
        WindowInspector.getGlobalWindowViews().forEach {
            it.findViewsWithText(matches, context.getString(R.string.action_cancel), View.FIND_VIEWS_WITH_TEXT)
        }
        val cancel = matches.single()
        val params = cancel.rootView.layoutParams as WindowManager.LayoutParams
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertTrue(cancel.performClick())
        main.idleFor(3, TimeUnit.SECONDS)
        assertFalse(cancel.isAttachedToWindow)
        assertNull(shadowOf(context).nextStartedActivity)

        service.captureActiveWindowIntoRead(CaptureMode.OPEN, captureRoot())
        assertNull(shadowOf(context).nextStartedActivity)
        main.idleFor(2, TimeUnit.SECONDS)
        val opened = shadowOf(context).nextStartedActivity
        assertFalse(opened.getBooleanExtra(ReaderAccessibilityIntents.EXTRA_AUTO_PLAY, false))
        assertNull(shadowOf(context).nextStartedActivity)
        service.onDestroy()
    }

    @Test fun secondFishTapAndInterruptionBothDiscardPendingDelivery() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(ReadAccessibilityService::class.java).create().get()
        service.captureActiveWindowIntoRead(CaptureMode.PLAY_NOW, captureRoot())
        service.onAccessibilityButtonTapped()
        service.captureActiveWindowIntoRead(CaptureMode.PLAY_NOW, captureRoot())
        service.onInterrupt()
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertNull(shadowOf(context).nextStartedActivity)
        service.onDestroy()
    }

    @Test
    @Config(qualifiers = "w376dp-h838dp-460dpi")
    fun unnamedPixelShortcutRegionMovesTheRealMenuWithTheFish() {
        val service = Robolectric.buildService(ReadAccessibilityService::class.java).create().get()
        val menu = AccessibilityPlaybackMenu(service, Handler(Looper.getMainLooper()), {}, {}, {})
        fun systemWindow(region: Rect) = AccessibilityWindowInfo.obtain().also {
            shadowOf(it).setType(AccessibilityWindowInfo.TYPE_SYSTEM)
            shadowOf(it).setBoundsInScreen(region)
        }
        val width = service.resources.displayMetrics.widthPixels
        val fish = Rect(width - 138, 218, width, 356)
        val movedFish = Rect(0, 900, 138, 1038)
        val statusBar = Rect(0, 0, width, 172)
        fun lookup(vararg regions: Rect): Rect? {
            shadowOf(service).setWindows(regions.map(::systemWindow))
            return service.shortcutBoundsOnScreen()
        }
        fun openAt(region: Rect): WindowManager.LayoutParams {
            val anchor = lookup(statusBar, region)
            assertEquals(region, anchor)
            menu.show(anchor)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            return WindowInspector.getGlobalWindowViews().single().layoutParams as WindowManager.LayoutParams
        }
        try {
            assertNull(lookup(statusBar, Rect(200, 218, 338, 356)))
            assertNull(lookup(fish, movedFish))
            val upper = openAt(fish)
            assertEquals(Gravity.TOP or Gravity.LEFT, upper.gravity)
            assertTrue(upper.x + upper.width <= fish.left)
            menu.dismiss()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            val lower = openAt(movedFish)
            assertTrue(lower.x >= movedFish.right)
            assertTrue(lower.y > upper.y)
        } finally {
            menu.dismiss()
            service.onDestroy()
        }
    }

    @Test
    fun serviceCanAnchorToTheNamedShortcutWindowButNotToUnrelatedOrFullscreenWindows() {
        val controller = Robolectric.buildService(ReadAccessibilityService::class.java).create()
        val service = controller.get()
        val shortcutTitle = service.getString(R.string.accessibility_service_label)
        fun window(title: String, bounds: Rect) = AccessibilityWindowInfo.obtain().also {
            shadowOf(it).setType(AccessibilityWindowInfo.TYPE_SYSTEM)
            shadowOf(it).setTitle(title)
            shadowOf(it).setBoundsInScreen(bounds)
        }
        val button = Rect(360, 300, 408, 348)
        try {
            shadowOf(service).setWindows(listOf(window("Volume", button), window(shortcutTitle, Rect(0, 0, 411, 800))))
            assertNull(service.shortcutBoundsOnScreen())
            shadowOf(service).setWindows(listOf(window(shortcutTitle, button)))
            assertEquals(button, service.shortcutBoundsOnScreen())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun docksOnEitherSideAndTracksTheButtonHeight() {
        val frame = Rect(12, 24, 452, 824)
        assertEquals(Point(68, 224), shortcutMenuPosition(frame, Rect(12, 300, 60, 348), 308, 200, 8))
        assertEquals(Point(88, 424), shortcutMenuPosition(frame, Rect(404, 500, 452, 548), 308, 200, 8))
        assertEquals(Point(68, 24), shortcutMenuPosition(frame, Rect(12, 24, 60, 72), 308, 200, 8))
        assertEquals(Point(88, 624), shortcutMenuPosition(frame, Rect(404, 776, 452, 824), 308, 200, 8))
    }

    @Test
    fun narrowViewportUsesTheSpaceAboveOrBelowInsteadOfCoveringTheFish() {
        val frame = Rect(0, 24, 320, 620)
        assertEquals(Point(0, 104), shortcutMenuPosition(frame, Rect(0, 48, 48, 96), 308, 200, 8))
        assertEquals(Point(12, 344), shortcutMenuPosition(frame, Rect(272, 552, 320, 600), 308, 200, 8))
    }

    @Test
    @Config(qualifiers = "w411dp-h800dp-mdpi")
    fun realMenuWindowMovesWhenReopenedAtANewAnchor() {
        val menu = AccessibilityPlaybackMenu(RuntimeEnvironment.getApplication(), Handler(Looper.getMainLooper()), {}, {}, {})
        fun openAt(anchor: Rect?): WindowManager.LayoutParams {
            menu.show(anchor)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            return WindowInspector.getGlobalWindowViews().single().layoutParams as WindowManager.LayoutParams
        }
        fun close() {
            menu.dismiss()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
        try {
            val leftButton = Rect(0, 240, 48, 288)
            val rightButton = Rect(363, 440, 411, 488)
            val left = openAt(leftButton)
            assertEquals(Gravity.TOP or Gravity.LEFT, left.gravity)
            val gap = left.x - leftButton.right
            assertTrue("Menu must not cover the shortcut", gap > 0)
            close()
            val right = openAt(rightButton)
            assertEquals(gap, rightButton.left - (right.x + right.width))
            assertEquals(rightButton.centerY() - leftButton.centerY(), right.y - left.y)
            close()
            assertEquals(Gravity.CENTER, openAt(null).gravity)
        } finally {
            close()
        }
    }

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
