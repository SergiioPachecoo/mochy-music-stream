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

    override fun onWindowVisibilityChanged(visibility: Int) {
        val webViewOwnsAudio = (SonaBridgeBus.isPlaying || SonaBridgeBus.isBuffering) && !SonaBridgeBus.playback.usingNativeAudio
        if (visibility != View.VISIBLE && webViewOwnsAudio) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}
