package org.read.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.read.mobile.ui.theme.LocalPdfReaderTheme
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderTextMenuRenderTest {
    @Test fun textAndLinkMenusStayCompactAndKeepActionsReachable() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            for (name in listOf("word", "link", "large")) {
                val large = name == "large"
                val link = if (name == "word") null else ReaderMenuLink(
                    if (large) "A long phrase that wraps across several lines" else "The original study",
                    "example.org", "https://example.org/article"
                )
                val view = ComposeView(controller.get())
                controller.get().setContentView(view, LayoutParams(252, LayoutParams.WRAP_CONTENT))
                val actions = mutableListOf<String>()
                view.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, if (large) 1.6f else 1f)) {
                        LocalPdfReaderTheme(darkTheme = name == "link") {
                            ReaderTextMenuContent(
                                word = if (link == null) "perspective" else "phrase",
                                link = link,
                                hasBookmark = name == "link",
                                onOpenLink = { actions += it },
                                onToggleBookmark = { actions += "bookmark" },
                                onFixPronunciation = { actions += "pronounce" },
                                onReport = { actions += "report" }
                            )
                        }
                    }
                }
                val main = shadowOf(Looper.getMainLooper())
                main.idleFor(100, TimeUnit.MILLISECONDS)
                assertTrue("Unexpected $name menu height: " + view.height,
                    view.height in 180..(if (large) 410 else 245))
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                val file = File("build/reports/text-menu", "$name.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

                fun tap(y: Int, expected: String?) {
                    assertEquals("Menu height changed", bitmap.height, view.height)
                    actions.clear()
                    val down = android.os.SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val now = android.os.SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(down, now, action, 100f, y.toFloat(), 0)
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                        main.idleFor(50, TimeUnit.MILLISECONDS)
                    }
                    assertEquals("$name at y=$y", listOfNotNull(expected), actions)
                }
                tap(22, link?.url)
                if (!large) {
                    // At normal text size, each row is a 48dp touch target.
                    tap(view.height - 123, "bookmark")
                    tap(view.height - 75, "pronounce")
                    tap(view.height - 27, "report")
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
