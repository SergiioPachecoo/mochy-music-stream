package com.sona.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class PlaybackSnapshot(
    val id: String = "",
    val title: String = "SONA",
    val artist: String = "Música y Radios",
    val album: String = "",
    val cover: String = "",
    val type: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

data class MediaEntry(
    val kind: String,
    val id: String,
    val title: String,
    val artist: String,
    val cover: String
)

data class LibrarySnapshot(
    val recent: List<MediaEntry> = emptyList(),
    val maxiflaix: List<MediaEntry> = emptyList(),
    val radios: List<MediaEntry> = emptyList()
)

object SonaBridgeBus {
    private const val PREFS_NAME = "sona_native_cache"
    private const val KEY_LIBRARY_JSON = "library_json"

    @Volatile
    var playback: PlaybackSnapshot = PlaybackSnapshot()
        private set

    @Volatile
    var library: LibrarySnapshot = LibrarySnapshot()
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    private var jsDispatcher: ((String) -> Unit)? = null

    @Volatile
    private var serviceListener: ((PlaybackSnapshot) -> Unit)? = null

    @Volatile
    private var libraryListener: (() -> Unit)? = null

    @Volatile
    private var pendingCommand: String? = null

    fun attachWebDispatcher(dispatcher: ((String) -> Unit)?) {
        jsDispatcher = dispatcher
        val pending = pendingCommand
        if (dispatcher != null && pending != null) {
            pendingCommand = null
            dispatcher(pending)
        }
    }

    fun attachServiceListeners(
        onPlayback: ((PlaybackSnapshot) -> Unit)?,
        onLibrary: (() -> Unit)?
    ) {
        serviceListener = onPlayback
        libraryListener = onLibrary
    }

    fun dispatchJsCommand(jsCall: String) {
        val d = jsDispatcher
        if (d != null) {
            d(jsCall)
        } else {
            pendingCommand = jsCall
        }
    }

    fun updatePlaybackFromJson(jsonStr: String) {
        try {
            val o = JSONObject(jsonStr)
            val snap = PlaybackSnapshot(
                id = o.optString("id", ""),
                title = o.optString("title", "SONA").ifBlank { "SONA" },
                artist = o.optString("artist", "Música y Radios"),
                album = o.optString("album", ""),
                cover = o.optString("cover", ""),
                type = o.optString("type", ""),
                isPlaying = o.optBoolean("isPlaying", false),
                positionMs = o.optLong("positionMs", 0L),
                durationMs = o.optLong("durationMs", 0L)
            )
            playback = snap
            isPlaying = snap.isPlaying
            serviceListener?.invoke(snap)
        } catch (_: Exception) {
        }
    }

    fun updateLibraryFromJson(context: Context, jsonStr: String) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LIBRARY_JSON, jsonStr)
                .apply()
            library = parseLibrary(jsonStr)
            libraryListener?.invoke()
        } catch (_: Exception) {
        }
    }

    fun loadCachedLibrary(context: Context) {
        if (library.radios.isNotEmpty() || library.recent.isNotEmpty()) return
        try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LIBRARY_JSON, null)
            if (!raw.isNullOrBlank()) {
                library = parseLibrary(raw)
            }
        } catch (_: Exception) {
        }
    }

    private fun parseLibrary(raw: String): LibrarySnapshot {
        val root = JSONObject(raw)
        fun parseArr(key: String, defKind: String): List<MediaEntry> {
            val arr = root.optJSONArray(key) ?: JSONArray()
            val out = ArrayList<MediaEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val id = it.optString("id", "")
                if (id.isBlank()) continue
                out.add(
                    MediaEntry(
                        kind = it.optString("kind", defKind),
                        id = id,
                        title = it.optString("title", "SONA"),
                        artist = it.optString("artist", ""),
                        cover = it.optString("cover", "")
                    )
                )
            }
            return out
        }
        return LibrarySnapshot(
            recent = parseArr("recent", "recent"),
            maxiflaix = parseArr("maxiflaix", "maxiflaix"),
            radios = parseArr("radios", "radio")
        )
    }
}
