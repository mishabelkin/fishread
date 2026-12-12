package org.read.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

// What a capture does with the page once it has the text.
internal enum class CaptureMode {
    // Hand the page to Read! (the plain tap inside Read!).
    OPEN,
    // Open it in Read! and start reading right away.
    PLAY_NOW,
    // Save it to "To read" in the background; the user stays where they are.
    PLAY_LATER
}

// While Read! is reading aloud, a tap on the system accessibility button
// (outside Read!) opens this small menu: playback controls plus "Play now" /
// "Play later" for the current page and a shortcut back to the app. Android only reports taps on that button,
// never long presses, so the tap is the only hook available.
private const val PLAYBACK_MENU_AUTO_DISMISS_MS = 8_000L
private const val PLAYBACK_MENU_STATE_REFRESH_MS = 400L
private const val PLAYBACK_MENU_LOG_TAG = "ReadPlaybackMenu"

internal class AccessibilityPlaybackMenu(
    private val context: Context,
    private val handler: Handler,
    private val onPlayNow: () -> Unit,
    private val onPlayLater: () -> Unit,
    private val onSwitchToApp: () -> Unit
) {
    private var rootView: View? = null
    private var playPauseButton: ImageButton? = null
    private val dismissRunnable = Runnable { dismiss() }
    private val refreshRunnable = Runnable { refreshPlayPauseIcon() }

    private var outsideDismissedAtMs: Long? = null

    val isShowing: Boolean
        get() = rootView != null

    // Tapping the accessibility button while the menu is open first delivers an
    // outside touch (which dismisses), then the button click; without this the
    // click would immediately reopen the menu.
    fun consumeRecentOutsideDismissal(): Boolean {
        val dismissedAt = outsideDismissedAtMs ?: return false
        outsideDismissedAtMs = null
        return SystemClock.elapsedRealtime() - dismissedAt < 600L
    }

    fun shouldOpen(): Boolean {
        val state = ReaderPlaybackStore.uiState.value
        return state.isPlaying && state.hasSegments
    }

    fun show(anchor: Rect? = null) {
        if (rootView != null) {
            return
        }
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xF2202124.toInt())
            }
            elevation = dp(6).toFloat()
        }

        // Stays visible after a pause from here, so Resume is one tap away.
        addPlaybackControls(panel, ::dp)

        val captureRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        captureRow.addView(
            pillButton(
                label = R.string.accessibility_menu_play_now,
                iconRes = R.drawable.ic_overlay_capture_play,
                filled = true,
                dp = ::dp,
                onClick = onPlayNow
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            }
        )
        captureRow.addView(
            pillButton(
                label = R.string.accessibility_menu_play_later,
                iconRes = R.drawable.ic_overlay_playlist_add,
                filled = false,
                dp = ::dp,
                onClick = onPlayLater
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(5)
            }
        )
        panel.addView(
            captureRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        panel.addView(
            pillButton(
                label = R.string.accessibility_menu_switch_to_app,
                filled = false,
                dp = ::dp,
                onClick = onSwitchToApp
            ),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )

        // A tap anywhere outside the panel closes it (and still reaches the app
        // underneath, since the window is not modal).
        panel.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismiss()
                outsideDismissedAtMs = SystemClock.elapsedRealtime()
                true
            } else {
                false
            }
        }

        val params = WindowManager.LayoutParams(
            dp(308).coerceAtMost(context.resources.displayMetrics.widthPixels),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (anchor == null) {
                gravity = Gravity.CENTER
            } else {
                gravity = Gravity.TOP or Gravity.LEFT
            }
        }
        // Use the actual measured panel and the system's fitted window origin.
        // Computing before the first draw avoids flashing the menu at (0, 0).
        if (anchor != null) panel.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                panel.viewTreeObserver.removeOnPreDrawListener(this)
                val frame = Rect().also(panel::getWindowVisibleDisplayFrame)
                if (frame.isEmpty) {
                    params.gravity = Gravity.CENTER
                } else {
                    val origin = IntArray(2).also(panel::getLocationOnScreen)
                    params.width = minOf(params.width, frame.width())
                    val position = shortcutMenuPosition(frame, anchor, params.width, panel.height, dp(8))
                    params.x = position.x - origin[0]
                    params.y = position.y - origin[1]
                }
                windowManager().updateViewLayout(panel, params)
                return false
            }
        })
        runCatching {
            windowManager().addView(panel, params)
            rootView = panel
            scheduleAutoDismiss()
        }.onFailure { Log.w(PLAYBACK_MENU_LOG_TAG, "Could not show playback menu", it) }
    }

    private fun addPlaybackControls(panel: LinearLayout, dp: (Int) -> Int) {
        val state = ReaderPlaybackStore.uiState.value
        panel.addView(
            TextView(context).apply {
                text = state.currentTitle
                setTextColor(0xCCFFFFFF.toInt())
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_HORIZONTAL
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(10))
        }
        fun controlButton(iconRes: Int, description: Int, sizeDp: Int, onClick: () -> Unit): ImageButton =
            ImageButton(context).apply {
                setImageResource(iconRes)
                contentDescription = context.getString(description)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x00000000)
                }
                setOnClickListener {
                    onClick()
                    scheduleAutoDismiss()
                }
                layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                    marginStart = dp(6)
                    marginEnd = dp(6)
                }
            }

        controls.addView(
            controlButton(R.drawable.ic_overlay_skip_previous, R.string.content_desc_previous_sentence, 48) {
                runCatching { ReaderPlaybackService.skipPrevious(context) }
                    .onFailure { Log.w(PLAYBACK_MENU_LOG_TAG, "skipPrevious failed", it) }
            }
        )
        val playPause = controlButton(playPauseIcon(state.isPlaying), playPauseDescription(state.isPlaying), 56) {
            togglePlayback()
        }.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
        }
        playPauseButton = playPause
        controls.addView(playPause)
        controls.addView(
            controlButton(R.drawable.ic_overlay_skip_next, R.string.content_desc_next_sentence, 48) {
                runCatching { ReaderPlaybackService.skipNext(context) }
                    .onFailure { Log.w(PLAYBACK_MENU_LOG_TAG, "skipNext failed", it) }
            }
        )
        panel.addView(controls)

        // Thin divider between "what is playing" and "this page".
        panel.addView(
            View(context).apply { setBackgroundColor(0x26FFFFFF) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))).apply { bottomMargin = dp(12) }
        )
    }

    private fun pillButton(
        label: Int,
        iconRes: Int = 0,
        filled: Boolean,
        dp: (Int) -> Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        val accent = 0xFF8AB4F8.toInt()
        val foreground = if (filled) 0xFF0B1D3A.toInt() else accent
        text = context.getString(label)
        setTextColor(foreground)
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        minimumHeight = dp(48)
        setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0)
        compoundDrawableTintList = ColorStateList.valueOf(foreground)
        compoundDrawablePadding = dp(6)
        setPadding(dp(12), dp(11), dp(14), dp(11))
        background = RippleDrawable(
            ColorStateList.valueOf(if (filled) 0x33000000 else 0x338AB4F8),
            GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                if (filled) {
                    setColor(accent)
                } else {
                    setColor(0x00000000)
                    setStroke(maxOf(1, dp(1)), accent)
                }
            },
            null
        )
        isClickable = true
        isFocusable = true
        setOnClickListener {
            dismiss()
            onClick()
        }
    }

    fun dismiss() {
        outsideDismissedAtMs = null
        handler.removeCallbacks(dismissRunnable)
        handler.removeCallbacks(refreshRunnable)
        rootView?.let { view ->
            runCatching { windowManager().removeView(view) }
        }
        rootView = null
        playPauseButton = null
    }

    private fun togglePlayback() {
        val playing = ReaderPlaybackStore.uiState.value.isPlaying
        val result = runCatching {
            if (playing) {
                ReaderPlaybackService.pause(context)
            } else {
                ReaderPlaybackService.play(context)
            }
        }
        if (result.isFailure) {
            // Background service-start limits can refuse the direct command;
            // the media session still accepts a media key.
            Log.w(PLAYBACK_MENU_LOG_TAG, "Direct playback command failed; sending media key", result.exceptionOrNull())
            dispatchMediaKey(if (playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
        }
        // Flip optimistically, then re-read the real state once the service acted.
        playPauseButton?.setImageResource(playPauseIcon(!playing))
        playPauseButton?.contentDescription = context.getString(playPauseDescription(!playing))
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, PLAYBACK_MENU_STATE_REFRESH_MS)
    }

    private fun refreshPlayPauseIcon() {
        val playing = ReaderPlaybackStore.uiState.value.isPlaying
        playPauseButton?.setImageResource(playPauseIcon(playing))
        playPauseButton?.contentDescription = context.getString(playPauseDescription(playing))
    }

    private fun dispatchMediaKey(keyCode: Int) {
        runCatching {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }.onFailure { Log.w(PLAYBACK_MENU_LOG_TAG, "Media key dispatch failed", it) }
    }

    private fun scheduleAutoDismiss() {
        handler.removeCallbacks(dismissRunnable)
        handler.postDelayed(dismissRunnable, PLAYBACK_MENU_AUTO_DISMISS_MS)
    }

    private fun windowManager(): WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun playPauseIcon(playing: Boolean): Int =
        if (playing) R.drawable.ic_overlay_pause else R.drawable.ic_overlay_play

    private fun playPauseDescription(playing: Boolean): Int =
        if (playing) R.string.content_desc_pause_reading else R.string.content_desc_resume_reading
}
