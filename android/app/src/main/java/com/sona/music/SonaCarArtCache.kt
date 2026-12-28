package com.sona.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/**
 * Thread-safe square 256x256 artwork cache for Android Auto Car App Library.
 * Loads both local SonaArtProvider content:// PNG tiles and remote https:// album covers
 * without ever blocking the main thread or tinting artwork monochrome.
 */
object SonaCarArtCache {
    private const val TARGET_PX = 256
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())

    private val cache = object : LruCache<String, Bitmap>(48) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    fun getOriginalIcon(
        context: Context,
        rawCoverUrl: String,
        fallbackNode: String = "recent",
        onLoaded: () -> Unit
    ): CarIcon {
        val url = rawCoverUrl.trim()
        val key = if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("content://")) {
            url
        } else {
            SonaCatalog.nodeArtUri(fallbackNode)
        }

        cache.get(key)?.let { bmp ->
            return CarIcon.createOriginalIcon(IconCompat.createWithBitmap(bmp))
        }

        triggerAsyncLoad(context.applicationContext, key, onLoaded)

        // Immediate crisp fallback while remote artwork downloads
        val fallbackKey = SonaCatalog.nodeArtUri(fallbackNode)
        val fallbackBmp = cache.get(fallbackKey) ?: loadContentBitmapSync(context.applicationContext, fallbackKey)?.also {
            cache.put(fallbackKey, it)
        }
        return if (fallbackBmp != null) {
            CarIcon.createOriginalIcon(IconCompat.createWithBitmap(fallbackBmp))
        } else {
            CarIcon.createOriginalIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
        }
    }

    private fun triggerAsyncLoad(appCtx: Context, uriStr: String, onLoaded: () -> Unit) {
        if (!inFlight.add(uriStr)) return
        ioScope.launch {
            try {
                val bmp = if (uriStr.startsWith("content://")) {
                    loadContentBitmapSync(appCtx, uriStr)
                } else {
                    loadRemoteBitmap(uriStr)
                }
                if (bmp != null) {
                    cache.put(uriStr, bmp)
                    mainHandler.post { onLoaded() }
                }
            } catch (_: Exception) {
            } finally {
                inFlight.remove(uriStr)
            }
        }
    }

    private fun loadContentBitmapSync(appCtx: Context, uriStr: String): Bitmap? {
        return try {
            appCtx.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                val raw = BitmapFactory.decodeStream(stream) ?: return null
                cropSquareAndScale(raw, TARGET_PX)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadRemoteBitmap(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SONA-Android-Auto/1.0")
            }
            if (conn.responseCode !in 200..299) return null
            val raw = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: return null
            cropSquareAndScale(raw, TARGET_PX)
        } catch (_: Exception) {
            null
        }
    }

    private fun cropSquareAndScale(src: Bitmap, size: Int): Bitmap {
        val w = src.width
        val h = src.height
        val side = minOf(w, h).coerceAtLeast(1)
        val x = (w - side) / 2
        val y = (h - side) / 2
        val square = if (w == h) src else Bitmap.createBitmap(src, x, y, side, side)
        val scaled = if (square.width == size && square.height == size) {
            square
        } else {
            Bitmap.createScaledBitmap(square, size, size, true)
        }
        if (square !== src && square !== scaled) square.recycle()
        if (src !== scaled) src.recycle()
        return scaled
    }
}
