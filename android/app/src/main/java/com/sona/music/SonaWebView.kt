package com.sona.music

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * Custom WebView that keeps Chromium's media pipeline awake in background / screen-off
 * and uses LAYER_TYPE_NONE so Chromium's own GPU tile compositor renders directly to the
 * hardware surface without fullscreen offscreen FBO texture thrashing (eliminating YouTube micro-cuts).
 */
class SonaWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    @Volatile
    var keepAliveInBackground: Boolean = true

    init {
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        isFocusable = true
        isFocusableInTouchMode = true
        // IMPORTANT: Keep LAYER_TYPE_NONE on Android WebView so Chromium's hardware tile
        // compositor draws directly without forcing a 10MB offscreen FBO copy per frame.
        setLayerType(View.LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (visibility != View.VISIBLE && keepAliveInBackground) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    fun wakeForBackgroundMedia() {
        try {
            super.onWindowVisibilityChanged(View.VISIBLE)
            onResume()
            resumeTimers()
        } catch (_: Exception) {
        }
    }
}
