package com.sona.music

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * Custom WebView that keeps audio streams alive when the user locks the screen
 * or switches apps while music/radios/MaxiFlaix are playing, and locks 120Hz
 * GPU hardware compositing + high renderer priority for crisp transitions.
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
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        // Keep Chromium's media pipeline awake even when MainActivity goes to background
        // (phone locked / Maps / Camera while using Android Auto) so switching from
        // MaxiFlaix/idle -> YouTube never hits a frozen WebView renderer.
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
