package org.read.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams
import android.view.View.MeasureSpec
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
class SummaryPanelRenderTest {
    private data class Preview(val name: String, val expanded: Boolean = false, val fontScale: Float = 1f, val dark: Boolean = false)

    @Test fun scrollableContentsSelectsTheBlockNotTheRowNumber() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val sections = (1..25).map { ReaderSection(it * 7, "Section $it") }
            val view = ComposeView(controller.get())
            controller.get().setContentView(view, LayoutParams(304, LayoutParams.WRAP_CONTENT))
            var selected: Int? = null
            view.setContent {
                LocalPdfReaderTheme(darkTheme = false) {
                    ReaderContentsList(sections, onDismiss = { error("Unexpected dismissal") }) { selected = it }
                }
            }
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(520, view.height)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val file = File("build/reports/summary-panel/sections.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

            // Below the 56dp header, in the center of the second 50dp row.
            val down = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, 100f, 131f, 0)
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                main.idleFor(50, TimeUnit.MILLISECONDS)
            }
            assertEquals(14, selected)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun renderPhoneWidthCollapsedAndExpanded() {
        val model = InstalledCleanupModelInfo("gemma-3n-E2B-it-int4.litertlm", "gemma-3n-E2B-it-int4.litertlm",
            "content://models/gemma", sizeBytes = 1024, lastModified = 1)
        val title = "Why the next generation of chips is being built closer to home"
        val base = ReaderDocument("Captured text", "https://www.example.org/technology/chips?share=1",
            DocumentKind.WEB, 1, 1, 1, emptyList(), emptyList(), listOf(ReaderBlock(ReaderBlockType.Heading, title),
                ReaderBlock(ReaderBlockType.Paragraph, "The article starts here.")))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            for ((name, expanded, fontScale, dark) in listOf(Preview("collapsed"), Preview("expanded", expanded = true),
                Preview("large-text", fontScale = 1.7f), Preview("dark", dark = true), Preview("warning"),
                Preview("contents"), Preview("contents-large", fontScale = 1.6f, dark = true))) {
                val doc = when {
                    expanded -> base.copy(summary = ReaderSummary(model.modelId, 1, "CPU", 12400, "source",
                        "Key points\n- Chip makers are moving closer to their customers.\n- Shorter routes reduce delays."))
                    name.startsWith("contents") -> base.copy(blocks = base.blocks +
                        ReaderBlock(ReaderBlockType.Heading, "First steps"))
                    else -> base
                }
                val view = ComposeView(controller.get())
                controller.get().setContentView(view)
                view.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        LocalPdfReaderTheme(darkTheme = dark) {
                            ReaderSummaryPanel(doc, PdfReaderUiState(), listOf(model), model.modelId, expanded,
                                {}, false, {}, {}, {}, {}, false, {}, {},
                                onSectionSelected = {},
                                warnings = if (name == "warning") setOf(ExtractionWarning.Incomplete) else emptySet())
                        }
                    }
                }
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                view.measure(MeasureSpec.makeMeasureSpec(336, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(800, MeasureSpec.AT_MOST))
                view.layout(0, 0, 336, view.measuredHeight)
                assertTrue("Unexpected panel height: " + view.height,
                    view.height in 72..(if (expanded) 720 else if (fontScale > 1) 300 else if (name == "warning" || name == "contents") 230 else 180))
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                if (!expanded) {
                    fun blueMinusGreen(pixel: Int) = android.graphics.Color.blue(pixel) - android.graphics.Color.green(pixel)
                    // Sample blank insets, not the text, icon, or divider.
                    val titleWash = bitmap.getPixel(view.width * 2 / 3, 5)
                    val actionStrip = bitmap.getPixel(view.width * 2 / 3, view.height - 5)
                    assertTrue("Summary strip should be visibly bluer than the title in $name",
                        blueMinusGreen(actionStrip) - blueMinusGreen(titleWash) >= 5)
                }
                val file = File("build/reports/summary-panel", "$name.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
