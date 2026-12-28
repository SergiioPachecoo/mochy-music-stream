package com.sona.music

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * Custom WebView that keeps audio streams alive when the user locks the screen
 * or switches apps while music/radios/MaxiFlaix are playing.
 */
class SonaWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    @Volatile
    var keepAliveInBackground: Boolean = true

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
