package com.sona.music

import android.content.Context
import android.content.Intent
import android.support.v4.media.session.MediaSessionCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

data class PlaybackSnapshot(
    val id: String = "",
    val title: String = "SONA",
    val artist: String = "Música y Radios",
    val album: String = "",
    val cover: String = "",
    val type: String = "",
    val streamUrl: String = "",
    val isPlaying: Boolean = false,
    val isFav: Boolean = false,
    val usingNativeAudio: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

data class MediaEntry(
    val kind: String,
    val id: String,
    val type: String = "",
    val title: String,
    val artist: String,
    val album: String = "",
    val cover: String = "",
    val streamUrl: String = ""
)

data class PlaylistEntry(
    val id: String,
    val name: String,
    val cover: String,
    val tracks: List<MediaEntry>
)

data class LibrarySnapshot(
    val recent: List<MediaEntry> = emptyList(),
    val maxiflaix: List<MediaEntry> = emptyList(),
    val radios: List<MediaEntry> = emptyList(),
    val playlists: List<PlaylistEntry> = emptyList()
)

sealed class NativeAudioCommand {
    data class Play(
        val id: String,
        val type: String,
        val title: String,
        val artist: String,
        val album: String,
        val cover: String,
        val streamUrl: String,
        val startPositionMs: Long,
        val volume: Float
    ) : NativeAudioCommand()

    data object Pause : NativeAudioCommand()
    data object Resume : NativeAudioCommand()
    data object Stop : NativeAudioCommand()
    data class Seek(val positionMs: Long) : NativeAudioCommand()
    data class Volume(val volume: Float) : NativeAudioCommand()
}

object SonaBridgeBus {
    private const val PREFS_NAME = "sona_native_cache"
    private const val KEY_LIBRARY_JSON = "library_json"

    @Volatile
    var playback: PlaybackSnapshot = PlaybackSnapshot()
        private set

    @Volatile
    var library: LibrarySnapshot = LibrarySnapshot(radios = SonaCatalog.builtinRadioEntries())
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var mediaSessionToken: MediaSessionCompat.Token? = null
        private set

    @Volatile
    private var jsDispatcher: ((String) -> Unit)? = null

    @Volatile
    private var servicePlaybackListener: ((PlaybackSnapshot) -> Unit)? = null

    @Volatile
    private var serviceLibraryListener: (() -> Unit)? = null

    @Volatile
    private var nativeCmdListener: ((NativeAudioCommand) -> Unit)? = null

    @Volatile
    private var carPlayHandler: ((String, String) -> Unit)? = null

    @Volatile
    private var carQueueProvider: (() -> List<MediaEntry>)? = null

    @Volatile
    private var pendingCarPlay: Pair<String, String>? = null

    @Volatile
    private var pendingCommand: String? = null

    @Volatile
    private var pendingNativeCmd: NativeAudioCommand? = null

    private val carRefreshListeners = CopyOnWriteArrayList<() -> Unit>()
    private val tokenListeners = CopyOnWriteArrayList<(MediaSessionCompat.Token) -> Unit>()

    fun addCarRefreshListener(listener: () -> Unit) {
        carRefreshListeners.addIfAbsent(listener)
    }

    fun removeCarRefreshListener(listener: () -> Unit) {
        carRefreshListeners.remove(listener)
    }

    private fun notifyCarUiChanged() {
        for (l in carRefreshListeners) {
            try { l() } catch (_: Exception) {}
        }
    }

    fun setMediaSessionToken(token: MediaSessionCompat.Token?) {
        mediaSessionToken = token
        if (token != null) {
            for (l in tokenListeners) {
                try { l(token) } catch (_: Exception) {}
            }
        }
    }

    fun addTokenListener(listener: (MediaSessionCompat.Token) -> Unit) {
        tokenListeners.addIfAbsent(listener)
        mediaSessionToken?.let { tok ->
            try { listener(tok) } catch (_: Exception) {}
        }
    }

    fun removeTokenListener(listener: (MediaSessionCompat.Token) -> Unit) {
        tokenListeners.remove(listener)
    }

    fun attachCarPlaybackBridge(
        onPlayKindId: ((String, String) -> Unit)?,
        queueProvider: (() -> List<MediaEntry>)?
    ) {
        carPlayHandler = onPlayKindId
        carQueueProvider = queueProvider
        val pending = pendingCarPlay
        if (onPlayKindId != null && pending != null) {
            pendingCarPlay = null
            onPlayKindId(pending.first, pending.second)
        }
    }

    fun playFromCar(context: Context, kind: String, id: String) {
        try {
            context.startService(Intent(context, SonaMediaService::class.java))
        } catch (_: Exception) {
        }
        val handler = carPlayHandler
        if (handler != null) {
            handler(kind, id)
        } else {
            pendingCarPlay = Pair(kind, id)
        }
    }

    fun getActiveCarQueue(): List<MediaEntry> {
        val native = try { carQueueProvider?.invoke().orEmpty() } catch (_: Exception) { emptyList() }
        if (native.isNotEmpty()) return native
        val lib = library
        if (lib.recent.isNotEmpty()) return lib.recent
        return lib.radios
    }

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
        onLibrary: (() -> Unit)?,
        onNativeCmd: ((NativeAudioCommand) -> Unit)?
    ) {
        servicePlaybackListener = onPlayback
        serviceLibraryListener = onLibrary
        nativeCmdListener = onNativeCmd
        val pCmd = pendingNativeCmd
        if (onNativeCmd != null && pCmd != null) {
            pendingNativeCmd = null
            onNativeCmd(pCmd)
        }
    }

    fun isWebAttached(): Boolean = jsDispatcher != null

    fun dispatchJsCommand(jsCall: String) {
        val d = jsDispatcher
        if (d != null) {
            d(jsCall)
        } else {
            pendingCommand = jsCall
        }
    }

    fun sendNativeAudioCommand(cmd: NativeAudioCommand) {
        val listener = nativeCmdListener
        if (listener != null) {
            listener(cmd)
        } else {
            pendingNativeCmd = cmd
        }
    }

    fun updatePlaybackDirect(snap: PlaybackSnapshot) {
        val trackChanged = playback.id != snap.id || playback.isPlaying != snap.isPlaying
        playback = snap
        isPlaying = snap.isPlaying
        if (trackChanged) notifyCarUiChanged()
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
                streamUrl = o.optString("streamUrl", ""),
                isPlaying = o.optBoolean("isPlaying", false),
                isFav = o.optBoolean("isFav", false),
                usingNativeAudio = o.optBoolean("usingNativeAudio", false),
                positionMs = o.optLong("positionMs", 0L),
                durationMs = o.optLong("durationMs", 0L)
            )
            val trackChanged = playback.id != snap.id || playback.isPlaying != snap.isPlaying
            playback = snap
            isPlaying = snap.isPlaying
            servicePlaybackListener?.invoke(snap)
            if (trackChanged) notifyCarUiChanged()
        } catch (_: Exception) {
        }
    }

    fun updateMaxiFlaixNative(items: List<MediaEntry>) {
        if (items.isEmpty()) return
        library = library.copy(maxiflaix = items)
        serviceLibraryListener?.invoke()
        notifyCarUiChanged()
    }

    fun updateLibraryFromJson(context: Context, jsonStr: String) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LIBRARY_JSON, jsonStr)
                .apply()
            library = parseLibrary(jsonStr)
            serviceLibraryListener?.invoke()
            notifyCarUiChanged()
        } catch (_: Exception) {
        }
    }

    fun loadCachedLibrary(context: Context) {
        try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LIBRARY_JSON, null)
            if (!raw.isNullOrBlank()) {
                val parsed = parseLibrary(raw)
                library = parsed.copy(
                    radios = if (parsed.radios.isNotEmpty()) parsed.radios else SonaCatalog.builtinRadioEntries(),
                    maxiflaix = if (parsed.maxiflaix.isNotEmpty()) parsed.maxiflaix else library.maxiflaix
                )
            } else if (library.radios.isEmpty()) {
                library = library.copy(radios = SonaCatalog.builtinRadioEntries())
            }
        } catch (_: Exception) {
            if (library.radios.isEmpty()) {
                library = library.copy(radios = SonaCatalog.builtinRadioEntries())
            }
        }
    }

    private fun parseLibrary(raw: String): LibrarySnapshot {
        val root = JSONObject(raw)
        fun parseArr(arr: JSONArray?, defKind: String): List<MediaEntry> {
            if (arr == null) return emptyList()
            val out = ArrayList<MediaEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val id = it.optString("id", "")
                if (id.isBlank()) continue
                val rawCover = it.optString("cover", "")
                val safeCover = when {
                    rawCover.startsWith("http://") || rawCover.startsWith("https://") -> rawCover
                    SonaCatalog.findRadioById(id) != null -> SonaCatalog.radioArtUri(id)
                    else -> ""
                }
                val radioDef = SonaCatalog.findRadioById(id)
                out.add(
                    MediaEntry(
                        kind = it.optString("kind", defKind),
                        id = id,
                        type = it.optString("type", radioDef?.type ?: defKind),
                        title = it.optString("title", "SONA"),
                        artist = it.optString("artist", radioDef?.artist ?: ""),
                        album = it.optString("album", ""),
                        cover = safeCover,
                        streamUrl = it.optString("streamUrl", radioDef?.streamUrl ?: "")
                    )
                )
            }
            return out
        }

        val plArr = root.optJSONArray("playlists") ?: JSONArray()
        val playlists = ArrayList<PlaylistEntry>(plArr.length())
        for (i in 0 until plArr.length()) {
            val p = plArr.optJSONObject(i) ?: continue
            val pid = p.optString("id", "")
            val pname = p.optString("name", "")
            if (pid.isBlank() || pname.isBlank()) continue
            val pCover = p.optString("cover", "").let { c ->
                if (c.startsWith("http://") || c.startsWith("https://")) c else SonaCatalog.nodeArtUri("lists")
            }
            playlists.add(
                PlaylistEntry(
                    id = pid,
                    name = pname,
                    cover = pCover,
                    tracks = parseArr(p.optJSONArray("tracks"), "pltrack")
                )
            )
        }

        val radiosParsed = parseArr(root.optJSONArray("radios"), "radio")
        return LibrarySnapshot(
            recent = parseArr(root.optJSONArray("recent"), "recent"),
            maxiflaix = parseArr(root.optJSONArray("maxiflaix"), "maxiflaix"),
            radios = if (radiosParsed.isNotEmpty()) radiosParsed else SonaCatalog.builtinRadioEntries(),
            playlists = playlists
        )
    }
}
