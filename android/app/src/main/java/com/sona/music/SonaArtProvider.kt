package com.sona.music

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Generates crisp 512x512 PNG station & category artwork tiles, transparent monochrome
 * Android Auto tab icons (/tab/), and black-bar-trimmed 1:1 HD square artwork (/sq/) on demand.
 */
class SonaArtProvider : ContentProvider() {

    companion object {
        /**
         * Strips black letterbox (top/bottom) and pillarbox (left/right) borders — common on
         * YouTube thumbnails (hqdefault.jpg / Art Tracks) — then center-crops to a crisp 1:1 square.
         */
        fun cropCleanSquare(src: Bitmap, targetSize: Int, isYtThumb: Boolean = false): Bitmap {
            val w = src.width
            val h = src.height
            if (w <= 2 || h <= 2) return src

            val sampleCount = 20
            fun isDarkRow(y: Int): Boolean {
                var dark = 0
                for (i in 0 until sampleCount) {
                    val x = ((i + 0.5f) * w / sampleCount).toInt().coerceIn(0, w - 1)
                    val px = src.getPixel(x, y)
                    val luma = maxOf(Color.red(px), Color.green(px), Color.blue(px))
                    if (luma <= 24) dark++
                }
                return dark >= (sampleCount * 85) / 100
            }

            fun isDarkCol(x: Int, yStart: Int, yEnd: Int): Boolean {
                var dark = 0
                val span = (yEnd - yStart).coerceAtLeast(1)
                for (i in 0 until sampleCount) {
                    val y = (yStart + ((i + 0.5f) * span / sampleCount).toInt()).coerceIn(yStart, yEnd - 1)
                    val px = src.getPixel(x, y)
                    val luma = maxOf(Color.red(px), Color.green(px), Color.blue(px))
                    if (luma <= 24) dark++
                }
                return dark >= (sampleCount * 85) / 100
            }

            val maxTrimY = (h * 0.24f).toInt()
            var top = 0
            while (top < maxTrimY && isDarkRow(top)) top++
            var bottom = h
            while (bottom > h - maxTrimY && bottom - 1 > top && isDarkRow(bottom - 1)) bottom--

            // YouTube 4:3 hqdefault/sddefault thumbnails always bake 12.5% black bars top & bottom
            val aspect = w.toFloat() / h.toFloat()
            if (isYtThumb && aspect in 1.28f..1.40f) {
                val minBar = (h * 0.128f).toInt()
                if (top < minBar) top = minBar
                if (h - bottom < minBar) bottom = h - minBar
            }

            if (bottom - top < (h * 0.35f).toInt()) {
                top = 0
                bottom = h
            }

            val maxTrimX = (w * 0.28f).toInt()
            var left = 0
            while (left < maxTrimX && isDarkCol(left, top, bottom)) left++
            var right = w
            while (right > w - maxTrimX && right - 1 > left && isDarkCol(right - 1, top, bottom)) right--

            if (right - left < (w * 0.35f).toInt()) {
                left = 0
                right = w
            }

            val activeW = (right - left).coerceAtLeast(1)
            val activeH = (bottom - top).coerceAtLeast(1)
            val side = minOf(activeW, activeH).coerceAtLeast(1)
            val cx = left + (activeW - side) / 2
            val cy = top + (activeH - side) / 2

            val cropped = if (cx == 0 && cy == 0 && side == w && side == h) {
                src
            } else {
                Bitmap.createBitmap(src, cx, cy, side, side)
            }
            val scaled = if (cropped.width == targetSize && cropped.height == targetSize) {
                cropped
            } else {
                Bitmap.createScaledBitmap(cropped, targetSize, targetSize, true)
            }
            if (cropped !== src && cropped !== scaled) cropped.recycle()
            if (src !== scaled) src.recycle()
            return scaled
        }
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/png"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val segments = uri.pathSegments ?: return null
        if (segments.size < 2) return null

        val category = segments[0]
        val rawKey = segments[1].removeSuffix(".png")
        val artDir = File(ctx.cacheDir, "aa_art_v3").apply { mkdirs() }
        val safeName = if (category == "sq") {
            "sq_${sha256Short(rawKey)}.png"
        } else {
            "${category}_${rawKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.png"
        }
        val outFile = File(artDir, safeName)

        if (!outFile.exists() || outFile.length() == 0L) {
            val bmp = when (category) {
                "tab" -> renderTransparentTabIcon(ctx, rawKey)
                "sq" -> renderRemoteSquareBitmap(rawKey) ?: renderTileBitmap("node", "recent")
                else -> renderTileBitmap(category, rawKey)
            }
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 92, fos)
            }
            bmp.recycle()
        }
        return ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun renderTransparentTabIcon(ctx: Context, tabKey: String): Bitmap {
        val size = 128
        val pad = 18
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp) // Transparent alpha=0 background so Android Auto tints ONLY the glyph!
        val resId = when (tabKey) {
            "recent" -> R.drawable.ic_car_home
            "maxiflaix" -> R.drawable.ic_car_maxiflaix
            "radios" -> R.drawable.ic_car_radio
            "lists" -> R.drawable.ic_car_lists
            else -> R.drawable.ic_car_home
        }
        val drawable = ContextCompat.getDrawable(ctx, resId)?.mutate()
        if (drawable != null) {
            drawable.setTint(Color.WHITE)
            drawable.setBounds(pad, pad, size - pad, size - pad)
            drawable.draw(c)
        }
        return bmp
    }

    private fun renderRemoteSquareBitmap(encodedUrl: String): Bitmap? {
        return try {
            val urlStr = String(
                Base64.decode(encodedUrl, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8
            )
            if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) return null
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5500
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) SONA/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode !in 200..299) return null
            val raw = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: return null
            cropCleanSquare(raw, 512, isYtThumb = SonaCatalog.isLetterboxedRemoteThumb(urlStr))
        } catch (_: Exception) {
            null
        }
    }

    private fun renderTileBitmap(category: String, key: String): Bitmap {
        val size = 512
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        var bgHex = "#241942"
        var accentHex = "#DFD9FA"
        var mainText = "SONA"
        var subText = "MÚSICA EN DIRECTO"

        if (category == "radio") {
            val st = SonaCatalog.findRadioById(key)
            if (st != null) {
                bgHex = st.tint
                mainText = st.title
                subText = st.artist.uppercase()
                accentHex = when {
                    key.contains("flaix_fm") -> "#FB7185"
                    key.contains("flaixbac") -> "#FB923C"
                    key.contains("los40_urban") -> "#FACC15"
                    key.contains("los40") -> "#F472B6"
                    key.contains("loca") -> "#38BDF8"
                    key.contains("rp_") -> "#67E8F9"
                    key.contains("fip_") -> "#E879F9"
                    else -> "#DFD9FA"
                }
            }
        } else {
            when (key) {
                "recent" -> { bgHex = "#1e1b3a"; accentHex = "#DFD9FA"; mainText = "Recientes"; subText = "RETOMA AL INSTANTE" }
                "maxiflaix" -> { bgHex = "#4c0a1d"; accentHex = "#FB7185"; mainText = "MaxiFlaix"; subText = "SESIONES DE 1 HORA" }
                "maxi_latest" -> { bgHex = "#5c0b22"; accentHex = "#FDA4AF"; mainText = "Última 1h"; subText = "MAXIFLAIX" }
                "maxi_random" -> { bgHex = "#33144a"; accentHex = "#DFD9FA"; mainText = "Aleatoria"; subText = "SESIÓN MAXIFLAIX" }
                "radios" -> { bgHex = "#13293d"; accentHex = "#38BDF8"; mainText = "Radios"; subText = "24 EMISORAS FM & HI-FI" }
                "lists" -> { bgHex = "#2a143d"; accentHex = "#E5A93C"; mainText = "Mis Listas"; subText = "PLAYLISTS SONA" }
                else -> { bgHex = "#1a1829"; accentHex = "#DFD9FA"; mainText = "SONA"; subText = "AUDIO EN DIRECTO" }
            }
        }

        val baseColor = safeParseColor(bgHex, 0xFF1F1B33.toInt())
        val accentColor = safeParseColor(accentHex, 0xFFDFD9FA.toInt())

        // Rich dark gradient background
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                lighten(baseColor, 1.35f),
                0xFF07080E.toInt(),
                Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        // Ambient chromatic glow orb
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.72f, size * 0.28f, size * 0.65f,
                Color.argb(128, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), glowPaint)

        // Subtle SONA equalizer motif in upper-left
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 255, 255, 255) }
        val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        val bars = floatArrayOf(46f, 88f, 66f, 38f)
        bars.forEachIndexed { idx, h ->
            val left = 52f + idx * 24f
            val top = 96f - h / 2f
            val r = RectF(left, top, left + 13f, top + h)
            c.drawRoundRect(r, 7f, 7f, if (idx == 3) goldPaint else barPaint)
        }

        // Bold crisp station / category title (auto-wrapped to 2 lines cleanly)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = if (mainText.length > 14) 50f else 62f
        }
        val lines = wrapTwoLines(mainText, titlePaint, size - 96f)
        var y = if (lines.size == 1) 360f else 318f
        for (ln in lines) {
            c.drawText(ln, 48f, y, titlePaint)
            y += titlePaint.textSize * 1.12f
        }

        // Clean accent sub-label
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 24f
            letterSpacing = 0.08f
        }
        val clippedSub = if (subText.length > 26) subText.take(25) + "…" else subText
        c.drawText(clippedSub, 50f, 448f, subPaint)

        return bmp
    }

    private fun wrapTwoLines(text: String, paint: Paint, maxW: Float): List<String> {
        if (paint.measureText(text) <= maxW) return listOf(text)
        val words = text.split(" ")
        val l1 = StringBuilder()
        val l2 = StringBuilder()
        var second = false
        for (w in words) {
            val cand = if (l1.isEmpty()) w else "$l1 $w"
            if (!second && paint.measureText(cand) <= maxW) {
                if (l1.isNotEmpty()) l1.append(' ')
                l1.append(w)
            } else {
                second = true
                if (l2.isNotEmpty()) l2.append(' ')
                l2.append(w)
            }
        }
        if (l1.isEmpty()) return listOf(text.take(16))
        val line2Str = l2.toString()
        return if (line2Str.isBlank()) listOf(l1.toString()) else listOf(l1.toString(), line2Str)
    }

    private fun safeParseColor(hex: String, fallback: Int): Int = try {
        Color.parseColor(hex)
    } catch (_: Exception) {
        fallback
    }

    private fun lighten(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
