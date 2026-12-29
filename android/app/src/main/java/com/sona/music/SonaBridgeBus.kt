package com.sona.music

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

data class MaxiProgressEntry(
    val positionSec: Int = 0,
    val durationSec: Int = 3600,
    val done: Boolean = false,
    val updatedAtSec: Long = 0L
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
    data class SetDsp(
        val eqEnabled: Boolean,
        val eqDb: FloatArray,
        val reverbWet: Float,
        val reverbSize: Float,
        val reverbPreset: String,
        val speed: Float,
        val is8D: Boolean
    ) : NativeAudioCommand()
    data class AudioRouteChanged(val added: Boolean) : NativeAudioCommand()
}

object SonaBridgeBus {
    private const val PREFS_NAME = "sona_native_cache"
    private const val KEY_LIBRARY_JSON = "library_json"
    private const val KEY_MAXI_PROGRESS_JSON = "maxi_progress_json"
    private const val MAXI_START_MIN_SEC = 15
    private const val MAXI_DONE_RATIO = 0.95
    private const val MAXI_DONE_TAIL_SEC = 45

    @Volatile
    var playback: PlaybackSnapshot = PlaybackSnapshot()
        private set

    @Volatile
    var library: LibrarySnapshot = LibrarySnapshot(radios = SonaCatalog.builtinRadioEntries())
        private set

    @Volatile
    var maxiProgress: Map<String, MaxiProgressEntry> = emptyMap()
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var isBuffering: Boolean = false
        private set

    @Volatile
    var isActivityForeground: Boolean = true

    @Volatile
    var lastInAppPlayElapsedMs: Long = 0L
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

    private val pendingNativeCmds = ArrayDeque<NativeAudioCommand>()
    private val audioDiagLog = ArrayDeque<String>()

    private val carRefreshListeners = CopyOnWriteArrayList<() -> Unit>()
    private val tokenListeners = CopyOnWriteArrayList<(MediaSessionCompat.Token) -> Unit>()

    fun markInAppPlayIntent(source: String = "ui") {
        lastInAppPlayElapsedMs = SystemClock.elapsedRealtime()
        logAudioEvent("UI", "PlayIntent($source)")
    }

    fun logAudioEvent(source: String, detail: String) {
        val ts = try {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        } catch (_: Exception) {
            "00:00:00"
        }
        val line = "$ts [$source] $detail"
        synchronized(audioDiagLog) {
            if (audioDiagLog.size >= 48) audioDiagLog.removeFirst()
            audioDiagLog.addLast(line)
        }
    }

    fun getAudioDiagLogJson(): String {
        val arr = JSONArray()
        synchronized(audioDiagLog) {
            for (line in audioDiagLog) arr.put(line)
        }
        return arr.toString()
    }

    fun clearAudioDiagLog() {
        synchronized(audioDiagLog) { audioDiagLog.clear() }
    }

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
        val queued: List<NativeAudioCommand> = synchronized(pendingNativeCmds) {
            nativeCmdListener = onNativeCmd
            if (onNativeCmd != null && pendingNativeCmds.isNotEmpty()) {
                val copy = pendingNativeCmds.toList()
                pendingNativeCmds.clear()
                copy
            } else {
                emptyList()
            }
        }
        if (onNativeCmd != null) {
            for (c in queued) {
                onNativeCmd(c)
            }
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
        val listener = synchronized(pendingNativeCmds) {
            val l = nativeCmdListener
            if (l == null) {
                if (cmd is NativeAudioCommand.Stop || cmd is NativeAudioCommand.Play) {
                    pendingNativeCmds.clear()
                }
                if (pendingNativeCmds.size < 16) {
                    pendingNativeCmds.addLast(cmd)
                }
            }
            l
        }
        listener?.invoke(cmd)
    }

    fun updatePlaybackDirect(snap: PlaybackSnapshot) {
        val trackChanged = playback.id != snap.id || playback.isPlaying != snap.isPlaying
        playback = snap
        isPlaying = snap.isPlaying
        isBuffering = false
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
            val justStartedPlaying = snap.isPlaying && (!playback.isPlaying || playback.id != snap.id)
            playback = snap
            isPlaying = snap.isPlaying
            isBuffering = o.optBoolean("buffering", false)
            if (justStartedPlaying && isActivityForeground) {
                markInAppPlayIntent("web_${snap.type.ifBlank { "media" }}")
            }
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
        loadCachedMaxiProgress(context)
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

    // ==================== MAXIFLAIX PROGRESS, RESUME & COMPLETION CACHE ====================
    fun loadCachedMaxiProgress(context: Context) {
        try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MAXI_PROGRESS_JSON, null)
            if (!raw.isNullOrBlank()) {
                val parsed = parseMaxiProgressJson(raw)
                if (parsed.isNotEmpty()) {
                    maxiProgress = mergeMaxiProgressMaps(maxiProgress, parsed)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun mergeMaxiProgressFromJson(context: Context, jsonStr: String) {
        try {
            val incoming = parseMaxiProgressJson(jsonStr)
            val merged = mergeMaxiProgressMaps(maxiProgress, incoming)
            maxiProgress = merged
            persistMaxiProgress(context, merged)
            serviceLibraryListener?.invoke()
            notifyCarUiChanged()
        } catch (_: Exception) {
        }
    }

    fun getMaxiProgressJson(context: Context): String {
        loadCachedMaxiProgress(context)
        return serializeMaxiProgress(maxiProgress)
    }

    fun recordNativeMaxiProgress(
        context: Context,
        id: String,
        posMs: Long,
        durMs: Long,
        forceDone: Boolean = false,
        allowEarlyOverwrite: Boolean = false,
        notifyWeb: Boolean = true
    ) {
        if (id.isBlank()) return
        val prev = maxiProgress[id]
        val d = maxOf(60, ((if (durMs > 0L) durMs else (prev?.durationSec?.toLong() ?: 3600L) * 1000L) / 1000L).toInt())
        var p = ((posMs.coerceAtLeast(0L)) / 1000L).toInt().coerceIn(0, d)
        val nowSec = System.currentTimeMillis() / 1000L
        var done = false

        if (forceDone) {
            p = d
            done = true
        } else {
            val autoDone = d >= 180 && (p.toDouble() / d.toDouble() >= MAXI_DONE_RATIO || (d - p) <= MAXI_DONE_TAIL_SEC)
            if (autoDone) {
                p = d
                done = true
            } else if (p < MAXI_START_MIN_SEC && !allowEarlyOverwrite) {
                if (prev != null && (prev.done || prev.positionSec >= MAXI_START_MIN_SEC)) return
                return
            }
        }

        val prevStatus = when {
            prev == null -> 0
            prev.done -> 2
            prev.positionSec >= MAXI_START_MIN_SEC -> 1
            else -> 0
        }
        val nextStatus = when {
            done -> 2
            p >= MAXI_START_MIN_SEC -> 1
            else -> 0
        }

        val updated = maxiProgress.toMutableMap()
        updated[id] = MaxiProgressEntry(positionSec = p, durationSec = d, done = done, updatedAtSec = nowSec)
        maxiProgress = updated
        persistMaxiProgress(context, updated)

        if (notifyWeb && isWebAttached()) {
            val single = JSONObject().apply {
                put(id, JSONObject().apply {
                    put("p", p)
                    put("d", d)
                    put("done", done)
                    put("u", nowSec)
                })
            }.toString()
            val quoted = JSONObject.quote(single)
            dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.onNativeMaxiProgress($quoted)")
        }

        if (prevStatus != nextStatus || forceDone || allowEarlyOverwrite) {
            serviceLibraryListener?.invoke()
            notifyCarUiChanged()
        }
    }

    fun getMaxiResumePositionMs(id: String): Long {
        val rec = maxiProgress[id] ?: return 0L
        if (rec.done) return 0L
        if (rec.positionSec < MAXI_START_MIN_SEC) return 0L
        if (rec.durationSec > 60 && rec.positionSec >= rec.durationSec - 20) return 0L
        return rec.positionSec.toLong() * 1000L
    }

    fun getLatestInProgressMaxi(): Pair<MediaEntry, MaxiProgressEntry>? {
        var bestEp: MediaEntry? = null
        var bestRec: MaxiProgressEntry? = null
        for (ep in library.maxiflaix) {
            val rec = maxiProgress[ep.id] ?: continue
            if (!rec.done && rec.positionSec >= MAXI_START_MIN_SEC) {
                if (bestRec == null || rec.updatedAtSec > bestRec.updatedAtSec) {
                    bestEp = ep
                    bestRec = rec
                }
            }
        }
        return if (bestEp != null && bestRec != null) Pair(bestEp, bestRec) else null
    }

    fun formatDurationMinSec(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        return "%d:%02d".format(safe / 60, safe % 60)
    }

    fun getMaxiStatusSubtitle(entry: MediaEntry): String {
        val rec = maxiProgress[entry.id]
        if (rec != null) {
            if (rec.done) {
                return "✓ Completado"
            }
            if (rec.positionSec >= MAXI_START_MIN_SEC) {
                val remMin = maxOf(1, (rec.durationSec - rec.positionSec + 59) / 60)
                return "Reanudar ${formatDurationMinSec(rec.positionSec)} · quedan ${remMin}m"
            }
        }
        return entry.artist.ifBlank { "Sesión 1 h" }
    }

    private fun parseMaxiProgressJson(raw: String): Map<String, MaxiProgressEntry> {
        val out = LinkedHashMap<String, MaxiProgressEntry>()
        val root = JSONObject(raw)
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = root.optJSONObject(k) ?: continue
            val p = v.optInt("p", 0).coerceAtLeast(0)
            val d = v.optInt("d", 3600).coerceAtLeast(60)
            val done = v.optBoolean("done", false)
            val u = v.optLong("u", 0L).coerceAtLeast(0L)
            if (!done && p < 1 && u == 0L) continue
            out[k] = MaxiProgressEntry(positionSec = p, durationSec = d, done = done, updatedAtSec = u)
        }
        return out
    }

    private fun mergeMaxiProgressMaps(
        base: Map<String, MaxiProgressEntry>,
        incoming: Map<String, MaxiProgressEntry>
    ): Map<String, MaxiProgressEntry> {
        val out = LinkedHashMap(base)
        for ((k, iv) in incoming) {
            val bv = out[k]
            if (bv == null || iv.updatedAtSec > bv.updatedAtSec) {
                out[k] = iv
            } else if (iv.updatedAtSec == bv.updatedAtSec) {
                out[k] = MaxiProgressEntry(
                    positionSec = maxOf(bv.positionSec, iv.positionSec),
                    durationSec = maxOf(bv.durationSec, iv.durationSec),
                    done = bv.done || iv.done,
                    updatedAtSec = bv.updatedAtSec
                )
            }
        }
        return out
    }

    private fun serializeMaxiProgress(map: Map<String, MaxiProgressEntry>): String {
        val root = JSONObject()
        for ((k, v) in map) {
            root.put(k, JSONObject().apply {
                put("p", v.positionSec)
                put("d", v.durationSec)
                put("done", v.done)
                put("u", v.updatedAtSec)
            })
        }
        return root.toString()
    }

    private fun persistMaxiProgress(context: Context, map: Map<String, MaxiProgressEntry>) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MAXI_PROGRESS_JSON, serializeMaxiProgress(map))
                .apply()
        } catch (_: Exception) {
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
