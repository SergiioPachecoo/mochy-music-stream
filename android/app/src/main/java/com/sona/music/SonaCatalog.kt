package com.sona.music

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class RadioDef(
    val id: String,
    val type: String,
    val title: String,
    val artist: String,
    val streamUrl: String,
    val tint: String
)

object SonaCatalog {
    private const val MAXIFLAIX_JSON_URL =
        "https://sergiiopachecoo.github.io/mochy-music-stream/maxiflaix.json"

    val BUILTIN_RADIOS: List<RadioDef> = listOf(
        RadioDef("es_los40_urban", "radio", "LOS40 Urban", "Reggaetón y Urbano", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40_URBANAAC.aac", "#3b1029"),
        RadioDef("es_flaix_fm", "radio", "Flaix FM", "Dance y Urban · Directo", "https://stream.flaixfm.cat/icecast", "#3f0c1a"),
        RadioDef("es_flaixbac", "radio", "Ràdio Flaixbac", "Éxitos y Pop 24/7", "https://stream.flaixbac.cat/icecast", "#3d1a0a"),
        RadioDef("es_los40_dance", "radio", "LOS40 Dance", "Electrónica y Club", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40_DANCEAAC.aac", "#1f1145"),
        RadioDef("es_loca_fm", "radio", "Loca FM", "Electrónica y Remember", "https://s3.we4stream.com:2020/stream/locafm", "#0b293d"),
        RadioDef("es_europa_fm", "radio", "Europa FM", "Pop y Actualidad", "https://one.cloudstreaming.eu/proxy/europa/stream", "#142147"),
        RadioDef("es_bikini_fm", "radio", "Bikini FM", "Remember Dance & 90s/00s", "https://stream.emisorasmusicales.net/radio/8030/bikinifm.mp3", "#380e36"),
        RadioDef("es_los40", "radio", "LOS40", "Éxitos España", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40AAC.aac", "#381224"),
        RadioDef("es_megastar", "radio", "MegaStar FM", "Solo Temazos", "https://flucast01-o-cloud.flumotion.com/cope/megastar.mp3", "#2d114d"),
        RadioDef("es_hit_fm", "radio", "Hit FM", "Top Hits Internacional", "https://bbhitfm.kissfmradio.cires21.com/bbhitfm.mp3", "#0b3326"),
        RadioDef("es_kiss_fm", "radio", "Kiss FM", "Pop Clásico & Baladas", "https://bbkissfm.kissfmradio.cires21.com/bbkissfm.mp3", "#3d0c20"),
        RadioDef("es_cadena_dial", "radio", "Cadena Dial", "Pop en Español", "https://playerservices.streamtheworld.com/api/livestream-redirect/CADENADIALAAC.aac", "#0a332e"),
        RadioDef("es_cadena100", "radio", "Cadena 100", "Variedad Musical", "https://flucast01-o-cloud.flumotion.com/cope/cadena100.mp3", "#1a330c"),
        RadioDef("es_los40_classic", "radio", "LOS40 Classic", "Clásicos 80s y 90s", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40_CLASSICAAC.aac", "#33200a"),
        RadioDef("es_rock_fm", "radio", "Rock FM", "Clásicos del Rock", "https://flucast01-o-cloud.flumotion.com/cope/rockfm.mp3", "#3d0f0f"),
        RadioDef("es_radiole", "radio", "Radiolé", "Flamenco y Rumba", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIOLEAAC.aac", "#3d0d16"),
        RadioDef("rp_main", "hifi", "Radio Paradise · Main", "Sin anuncios · 320k AAC", "https://stream.radioparadise.com/aac-320", "#0d2936"),
        RadioDef("rp_mellow", "hifi", "Radio Paradise · Mellow", "Chill & Acústico · 320k", "https://stream.radioparadise.com/mellow-320", "#1f1a3d"),
        RadioDef("rp_rock", "hifi", "Radio Paradise · Rock", "Rock Audiófilo · 320k", "https://stream.radioparadise.com/rock-320", "#361812"),
        RadioDef("rp_global", "hifi", "Radio Paradise · Global", "Sonidos del Mundo · 320k", "https://stream.radioparadise.com/global-320", "#0f3026"),
        RadioDef("fip_main", "hifi", "FIP · Radio France", "Selección Eclectic · Hi-Fi", "https://icecast.radiofrance.fr/fip-hifi.aac", "#380c2c"),
        RadioDef("fip_groove", "hifi", "FIP · Groove & Soul", "Funk, Soul & R&B · Hi-Fi", "https://icecast.radiofrance.fr/fipgroove-hifi.aac", "#38210b"),
        RadioDef("fip_electro", "hifi", "FIP · Electro", "House & Electrónica · Hi-Fi", "https://icecast.radiofrance.fr/fipelectro-hifi.aac", "#0c2640"),
        RadioDef("fip_hiphop", "hifi", "FIP · Hip-Hop", "Rap & Beats · Hi-Fi", "https://icecast.radiofrance.fr/fiphiphop-hifi.aac", "#26133d")
    )

    fun radioArtUri(radioId: String): String =
        "content://${BuildConfig.APPLICATION_ID}.art/radio/$radioId.png"

    fun nodeArtUri(nodeKey: String): String =
        "content://${BuildConfig.APPLICATION_ID}.art/node/$nodeKey.png"

    fun tabIconUri(tabKey: String): String =
        "content://${BuildConfig.APPLICATION_ID}.art/tab/$tabKey.png"

    fun isLetterboxedRemoteThumb(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("ytimg.com") || low.contains("youtube.com") || low.contains("ggpht.com")
    }

    fun squareProxyArtUri(remoteUrl: String): String {
        val b64 = Base64.encodeToString(
            remoteUrl.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return "content://${BuildConfig.APPLICATION_ID}.art/sq/$b64.png"
    }

    fun builtinRadioEntries(): List<MediaEntry> = BUILTIN_RADIOS.map {
        MediaEntry(
            kind = "radio",
            id = it.id,
            type = it.type,
            title = it.title,
            artist = it.artist,
            album = if (it.type == "hifi") "Hi-Fi 320k" else "Radio Directo",
            cover = radioArtUri(it.id),
            streamUrl = it.streamUrl
        )
    }

    fun findRadioById(id: String): RadioDef? = BUILTIN_RADIOS.firstOrNull { it.id == id }

    suspend fun fetchLiveMaxiFlaix(): List<MediaEntry> = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(MAXIFLAIX_JSON_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return@withContext emptyList()
            val raw = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(raw)
            val fallbackCover = root.optString("cover", "")
            val eps = root.optJSONArray("episodes") ?: return@withContext emptyList()
            val out = ArrayList<MediaEntry>(minOf(eps.length(), 40))
            for (i in 0 until minOf(eps.length(), 40)) {
                val e = eps.optJSONObject(i) ?: continue
                val id = e.optString("id", "")
                val stream = e.optString("streamUrl", "")
                if (id.isBlank() || stream.isBlank()) continue
                out.add(
                    MediaEntry(
                        kind = "maxiflaix",
                        id = id,
                        type = "maxiflaix",
                        title = e.optString("title", "MaxiFlaix"),
                        artist = e.optString("weekLabel", e.optString("dayLabel", "MaxiFlaix · Sesión 1 h")),
                        album = "MaxiFlaix · Flaix FM",
                        cover = e.optString("cover", fallbackCover).ifBlank { fallbackCover },
                        streamUrl = stream
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
