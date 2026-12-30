package com.sona.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes as SysAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media.session.MediaButtonReceiver
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class SonaMediaService : MediaBrowserServiceCompat() {

    companion object {
        private const val CHANNEL_ID = "sona_playback_channel"
        private const val NOTIF_ID = 4041
        private const val ROOT_ID = "sona_root"
        private const val NODE_RECENT = "node_recent"
        private const val NODE_MAXIFLAIX = "node_maxiflaix"
        private const val NODE_RADIOS = "node_radios"
        private const val NODE_LISTS = "node_lists"
        private const val PL_PREFIX = "node_pl::"

        private const val CUSTOM_ACTION_FAV = "com.sona.music.ACTION_TOGGLE_FAV"
        private const val CUSTOM_ACTION_RANDOM_MAXI = "com.sona.music.ACTION_RANDOM_MAXI"
        private const val CUSTOM_ACTION_REWIND_30 = "com.sona.music.ACTION_REWIND_30"
        private const val CUSTOM_ACTION_FORWARD_30 = "com.sona.music.ACTION_FORWARD_30"
        private const val SKIP_DELTA_MS = 30_000L

        private const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_LIST_ITEM = 1
        private const val CONTENT_STYLE_GRID_ITEM = 2
    }

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private var exoPlayer: ExoPlayer? = null
    @OptIn(UnstableApi::class)
    private val sonaDspProcessor = SonaDspAudioProcessor()
    private var lastNativeSpeed: Float = 1.0f
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var cachedArtUrl: String = ""
    private var cachedArtBitmap: Bitmap? = null
    private var inFlightArtUrl: String = ""
    private var lastNotifSig: String = ""
    private var lastMetaSig: String = ""
    private var lastSessionSig: String = ""
    private var isForegroundActive = false
    private var nativeModeActive = false
    private var nativeTrack: PlaybackSnapshot = PlaybackSnapshot()
    private var nativeQueue: List<MediaEntry> = emptyList()
    private var nativeQueueIdx: Int = -1
    private var nativeTrackUserPicked: Boolean = true
    private var lastNativeMaxiSaveMs: Long = 0L
    private var lastNativeVolume: Float = 1.0f
    private var nativeRetryCount: Int = 0
    private var retryingNative: Boolean = false
    private var lastMediaBtnElapsedMs: Long = 0L
    private var lastBtPlayElapsedMs: Long = 0L
    private var retryRunnable: Runnable? = null
    private var noisyVerifyRunnable: Runnable? = null

    private var nativeFocusRequest: AudioFocusRequest? = null
    private var hasNativeAudioFocus: Boolean = false
    private var resumeOnFocusGain: Boolean = false
    private var focusReclaimCount: Int = 0

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        mainHandler.post {
            val player = exoPlayer
            when (focusChange) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasNativeAudioFocus = true
                    focusReclaimCount = 0
                    SonaBridgeBus.logAudioEvent("Focus", "GAIN(resume=$resumeOnFocusGain)")
                    if (nativeModeActive && player != null) {
                        player.volume = lastNativeVolume.coerceIn(0f, 1f)
                        if (resumeOnFocusGain) {
                            resumeOnFocusGain = false
                            player.play()
                            pushNativeStateToAll(player, ended = false)
                        }
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    SonaBridgeBus.logAudioEvent("Focus", "LOSS_TRANSIENT_DUCK")
                    if (nativeModeActive && player != null) {
                        player.volume = (lastNativeVolume * 0.25f).coerceIn(0.05f, 0.35f)
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    SonaBridgeBus.logAudioEvent("Focus", "LOSS_TRANSIENT")
                    if (nativeModeActive && player != null && (player.isPlaying || player.playWhenReady)) {
                        resumeOnFocusGain = true
                        player.pause()
                        pushNativeStateToAll(player, ended = false)
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    hasNativeAudioFocus = false
                    val sinceInAppPlay = SystemClock.elapsedRealtime() - SonaBridgeBus.lastInAppPlayElapsedMs
                    if (nativeModeActive &&
                        player != null &&
                        SonaBridgeBus.isActivityForeground &&
                        SonaBridgeBus.lastInAppPlayElapsedMs > 0L &&
                        sinceInAppPlay in 0L..1800L &&
                        focusReclaimCount < 1
                    ) {
                        focusReclaimCount++
                        SonaBridgeBus.logAudioEvent("Focus", "LOSS ignored & reclaiming (+${sinceInAppPlay}ms)")
                        mainHandler.postDelayed({
                            if (nativeModeActive && SonaBridgeBus.isActivityForeground) {
                                requestNativeAudioFocus()
                                exoPlayer?.let { p ->
                                    p.volume = lastNativeVolume.coerceIn(0f, 1f)
                                    if (!p.isPlaying) p.play()
                                    pushNativeStateToAll(p, ended = false)
                                }
                            }
                        }, 140L)
                    } else {
                        resumeOnFocusGain = false
                        SonaBridgeBus.logAudioEvent("Focus", "LOSS -> pause")
                        if (nativeModeActive && player != null) {
                            flushNativeMaxiProgress(player, forceDone = false, allowEarly = false)
                            player.pause()
                            pushNativeStateToAll(player, ended = false)
                        }
                    }
                }
            }
        }
    }

    private fun hasConnectedExternalAudioOutput(): Boolean {
        return try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { d ->
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Exception) {
            false
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            val wasNative = nativeModeActive
            val player = exoPlayer
            val wasPlaying = if (wasNative) {
                player != null && (player.isPlaying || player.playWhenReady)
            } else {
                SonaBridgeBus.isPlaying
            }
            if (!wasPlaying) return

            val sinceInAppPlay = SystemClock.elapsedRealtime() - SonaBridgeBus.lastInAppPlayElapsedMs
            SonaBridgeBus.logAudioEvent("Noisy", "BECOMING_NOISY(native=$wasNative, +${sinceInAppPlay}ms)")

            // Pause immediately so audio never leaks out of the speaker on real headphone unplug.
            if (wasNative && player != null) {
                flushNativeMaxiProgress(player, forceDone = false, allowEarly = false)
                player.pause()
                pushNativeStateToAll(player, ended = false)
            } else {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.pause()")
            }

            // If this fired right after Play during a Bluetooth codec/profile switch and headphones
            // are STILL connected 450ms later, recover automatically instead of sticking paused.
            if (SonaBridgeBus.lastInAppPlayElapsedMs > 0L && sinceInAppPlay in 0L..3500L) {
                noisyVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                val verify = Runnable {
                    if (hasConnectedExternalAudioOutput()) {
                        SonaBridgeBus.logAudioEvent("Noisy", "Headphones still connected -> auto-resuming")
                        if (wasNative && nativeModeActive && exoPlayer != null) {
                            resumeOrReconnectNative(exoPlayer!!)
                        } else if (!wasNative) {
                            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.play()")
                        }
                    }
                }
                noisyVerifyRunnable = verify
                mainHandler.postDelayed(verify, 450L)
            }
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val player = exoPlayer
            if (nativeModeActive && player != null) {
                pushNativeStateToAll(player, ended = false, isRoutineTick = true)
                if (player.isPlaying || retryingNative || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)) {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        SonaBridgeBus.loadCachedLibrary(applicationContext)
        createNotificationChannel()

        try {
            ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SONA::PlaybackWakeLock").apply {
            setReferenceCounted(false)
        }

        initExoPlayer()

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSessionCompat(this, "SONA_MEDIA_SESSION").apply {
            setSessionActivity(sessionActivityIntent)
            setCallback(sessionCallback)
            isActive = true
        }
        sessionToken = mediaSession.sessionToken
        SonaBridgeBus.setMediaSessionToken(mediaSession.sessionToken)

        SonaBridgeBus.attachServiceListeners(
            onPlayback = { snap ->
                mainHandler.post {
                    if (!snap.usingNativeAudio) {
                        val webBuffering = SonaBridgeBus.isBuffering
                        // Never let a stale/idle syncPlayback kill an active native ExoPlayer stream!
                        // Native streams are stopped explicitly via NativeAudioCommand.Stop, or when YouTube takes over.
                        if (nativeModeActive) {
                            if (snap.isPlaying && snap.type == "youtube") {
                                stopExoInternal()
                                ensureForegroundBeforePlay(snap)
                                updateSessionAndNotification(snap, forceSessionSync = true, isBuffering = webBuffering)
                            }
                            return@post
                        }
                        if (snap.isPlaying) {
                            ensureForegroundBeforePlay(snap)
                        }
                        updateSessionAndNotification(snap, forceSessionSync = true, isBuffering = webBuffering)
                    } else {
                        if (nativeTrack.isFav != snap.isFav) {
                            nativeTrack = nativeTrack.copy(isFav = snap.isFav)
                            updateSessionAndNotification(nativeTrack, forceSessionSync = true)
                        }
                    }
                }
            },
            onLibrary = {
                notifyAllTrees()
            },
            onNativeCmd = { cmd ->
                mainHandler.post { handleNativeCommand(cmd) }
            }
        )

        SonaBridgeBus.attachCarPlaybackBridge(
            onPlayKindId = { kind, id ->
                mainHandler.post { playByKindAndId(kind, id) }
            },
            queueProvider = { nativeQueue }
        )

        // Proactively refresh live MaxiFlaix catalog natively so Android Auto works with phone locked!
        serviceScope.launch {
            val eps = SonaCatalog.fetchLiveMaxiFlaix()
            if (eps.isNotEmpty()) {
                SonaBridgeBus.updateMaxiFlaixNative(eps)
            }
        }

        updateSessionAndNotification(SonaBridgeBus.playback)
    }

    private fun requestNativeAudioFocus(): Boolean {
        val sysAttrs = SysAudioAttributes.Builder()
            .setUsage(SysAudioAttributes.USAGE_MEDIA)
            .setContentType(SysAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = nativeFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(sysAttrs)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
            .build().also { nativeFocusRequest = it }

        val res = try {
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        return when (res) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                hasNativeAudioFocus = true
                resumeOnFocusGain = false
                SonaBridgeBus.logAudioEvent("Focus", "GRANTED")
                true
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                hasNativeAudioFocus = false
                resumeOnFocusGain = true
                SonaBridgeBus.logAudioEvent("Focus", "DELAYED")
                false
            }
            else -> {
                hasNativeAudioFocus = false
                // Workaround for Android 15 / Samsung One UI 7 foreground-service audio focus bug (#375228130):
                // if the user explicitly tapped Play inside our visible foreground Activity, do not deadlock playback!
                val sinceInAppPlay = SystemClock.elapsedRealtime() - SonaBridgeBus.lastInAppPlayElapsedMs
                val allowFgFallback = SonaBridgeBus.isActivityForeground &&
                    SonaBridgeBus.lastInAppPlayElapsedMs > 0L &&
                    sinceInAppPlay in 0L..3500L
                SonaBridgeBus.logAudioEvent("Focus", if (allowFgFallback) "FAILED -> fg fallback" else "FAILED")
                allowFgFallback
            }
        }
    }

    private fun abandonNativeAudioFocus() {
        resumeOnFocusGain = false
        hasNativeAudioFocus = false
        nativeFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureForegroundBeforePlay(snap: PlaybackSnapshot) {
        if (!isForegroundActive) {
            val resolvedCover = resolveDisplayCover(snap.id, snap.cover)
            val artBmp = if (resolvedCover == cachedArtUrl) cachedArtBitmap else null
            postOrUpdateNotification(snap.copy(isPlaying = true), artBmp)
        }
    }

    @OptIn(UnstableApi::class)
    private fun initExoPlayer() {
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent("Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 SONA/${BuildConfig.VERSION_NAME}")

        // Generous 3-minute forward buffer + 30s instant RAM back-buffer eliminates MaxiFlaix micro-stutters
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                45_000,   // minBufferMs (45s)
                180_000,  // maxBufferMs (180s = 3 min ahead)
                1_200,    // bufferForPlaybackMs (fast 1.2s start)
                3_000     // bufferForPlaybackAfterRebufferMs
            )
            .setBackBuffer(30_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(sonaDspProcessor))
                    .build()
            }
        }

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK) // Holds CPU + high-perf WifiLock so screen-off Wi-Fi PSM never drops MaxiFlaix packets
            .setAudioAttributes(attrs, false) // Managed explicitly via requestNativeAudioFocus() for Android 15 + WebView safety
            .setHandleAudioBecomingNoisy(false) // Handled centrally by noisyReceiver with Bluetooth glitch guard
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!nativeModeActive) return
                        SonaBridgeBus.logAudioEvent("Exo", "isPlaying=$isPlaying state=${this@apply.playbackState} pwr=${this@apply.playWhenReady}")
                        if (isPlaying) {
                            nativeRetryCount = 0
                            retryingNative = false
                        }
                        if (!isPlaying && !this@apply.playWhenReady && nativeTrack.type == "maxiflaix") {
                            flushNativeMaxiProgress(this@apply, forceDone = false, allowEarly = false)
                        }
                        pushNativeStateToAll(this@apply, ended = false)
                        mainHandler.removeCallbacks(progressTicker)
                        if (isPlaying || retryingNative || (this@apply.playWhenReady && this@apply.playbackState == Player.STATE_BUFFERING)) {
                            mainHandler.postDelayed(progressTicker, 1000L)
                        }
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (!nativeModeActive) return
                        SonaBridgeBus.logAudioEvent("Exo", "playWhenReady=$playWhenReady reason=$reason")
                        if (!playWhenReady && nativeTrack.type == "maxiflaix") {
                            flushNativeMaxiProgress(this@apply, forceDone = false, allowEarly = false)
                        }
                        pushNativeStateToAll(this@apply, ended = false)
                    }

                    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                        if (!nativeModeActive) return
                        SonaBridgeBus.logAudioEvent("Exo", "suppression=$playbackSuppressionReason")
                        pushNativeStateToAll(this@apply, ended = false)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!nativeModeActive) return
                        if (playbackState == Player.STATE_READY) {
                            nativeRetryCount = 0
                            retryingNative = false
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            retryingNative = false
                            if (nativeTrack.type == "maxiflaix") {
                                flushNativeMaxiProgress(this@apply, forceDone = true, allowEarly = true)
                            }
                            pushNativeStateToAll(this@apply, ended = true)
                            if (!SonaBridgeBus.isWebAttached()) {
                                skipNativeQueue(1)
                            }
                        } else if (playbackState == Player.STATE_IDLE && this@apply.playerError != null && nativeRetryCount < 3) {
                            // Keep UI in buffering state while onPlayerError schedules an automatic reconnect.
                            retryingNative = true
                            pushNativeStateToAll(this@apply, ended = false)
                        } else {
                            pushNativeStateToAll(this@apply, ended = false)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!nativeModeActive) return
                        SonaBridgeBus.logAudioEvent("ExoErr", "${error.errorCodeName}: ${error.message?.take(60) ?: ""}")
                        val url = nativeTrack.streamUrl
                        if (url.isNotBlank() && nativeRetryCount < 3) {
                            nativeRetryCount++
                            retryingNative = true
                            val delayMs = when (nativeRetryCount) {
                                1 -> 1200L
                                2 -> 2500L
                                else -> 4500L
                            }
                            val savedPos = if (nativeTrack.type == "maxiflaix") {
                                this@apply.currentPosition.coerceAtLeast(nativeTrack.positionMs)
                            } else {
                                0L
                            }
                            retryRunnable?.let { mainHandler.removeCallbacks(it) }
                            val r = Runnable {
                                if (!nativeModeActive || nativeTrack.streamUrl != url) return@Runnable
                                try {
                                    ensureForegroundBeforePlay(nativeTrack)
                                    requestNativeAudioFocus()
                                    this@apply.volume = lastNativeVolume.coerceIn(0f, 1f)
                                    if (savedPos > 0L) {
                                        this@apply.setMediaItem(MediaItem.fromUri(url), savedPos)
                                    } else {
                                        this@apply.setMediaItem(MediaItem.fromUri(url))
                                    }
                                    this@apply.prepare()
                                    this@apply.play()
                                } catch (_: Exception) {
                                }
                            }
                            retryRunnable = r
                            mainHandler.postDelayed(r, delayMs)
                            pushNativeStateToAll(this@apply, ended = false)
                        } else {
                            retryingNative = false
                            pushNativeStateToAll(this@apply, ended = false)
                            if (SonaBridgeBus.isWebAttached()) {
                                val msg = JSONObject.quote("No se pudo conectar el audio (${error.errorCodeName})")
                                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.onNativeError($msg)")
                            }
                        }
                    }
                })
            }
    }

    private fun cancelPendingRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        retryingNative = false
    }

    private fun resumeOrReconnectNative(player: ExoPlayer) {
        cancelPendingRetry()
        nativeRetryCount = 0
        focusReclaimCount = 0
        ensureForegroundBeforePlay(nativeTrack)
        if (!requestNativeAudioFocus()) {
            pushNativeStateToAll(player, ended = false)
            return
        }
        player.volume = lastNativeVolume.coerceIn(0f, 1f)
        val isLive = nativeTrack.type == "radio" || nativeTrack.type == "hifi"
        val needsPrepare = isLive ||
            player.playbackState == Player.STATE_IDLE ||
            player.playbackState == Player.STATE_ENDED ||
            player.currentMediaItem == null
        if (needsPrepare && nativeTrack.streamUrl.isNotBlank()) {
            val targetPos = if (nativeTrack.type == "maxiflaix") {
                nativeTrack.positionMs.coerceAtLeast(SonaBridgeBus.getMaxiResumePositionMs(nativeTrack.id))
            } else {
                0L
            }
            if (targetPos > 0L) {
                player.setMediaItem(MediaItem.fromUri(nativeTrack.streamUrl), targetPos)
            } else {
                player.setMediaItem(MediaItem.fromUri(nativeTrack.streamUrl))
            }
            player.prepare()
        }
        player.play()
        pushNativeStateToAll(player, ended = false)
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.postDelayed(progressTicker, 1000L)
    }

    private fun flushNativeMaxiProgress(player: ExoPlayer, forceDone: Boolean, allowEarly: Boolean) {
        if (!nativeModeActive || nativeTrack.type != "maxiflaix" || nativeTrack.id.isBlank()) return
        val dur = if (player.duration > 0L && player.duration != C.TIME_UNSET) player.duration else nativeTrack.durationMs
        val pos = player.currentPosition.coerceAtLeast(0L)
        lastNativeMaxiSaveMs = System.currentTimeMillis()
        SonaBridgeBus.recordNativeMaxiProgress(
            context = applicationContext,
            id = nativeTrack.id,
            posMs = pos,
            durMs = dur,
            forceDone = forceDone,
            allowEarlyOverwrite = allowEarly,
            notifyWeb = true
        )
    }

    private fun handleNativeCommand(cmd: NativeAudioCommand) {
        val player = exoPlayer ?: return
        when (cmd) {
            is NativeAudioCommand.Play -> {
                cancelPendingRetry()
                nativeRetryCount = 0
                focusReclaimCount = 0
                if (nativeModeActive && nativeTrack.type == "maxiflaix" && nativeTrack.id != cmd.id) {
                    flushNativeMaxiProgress(player, forceDone = false, allowEarly = false)
                }
                val safeCover = resolveDisplayCover(cmd.id, cmd.cover)
                nativeModeActive = true
                lastNativeMaxiSaveMs = 0L
                val safeVol = if (cmd.volume.isNaN() || cmd.volume <= 0.01f) 1.0f else cmd.volume.coerceIn(0.05f, 1f)
                lastNativeVolume = safeVol
                nativeTrack = PlaybackSnapshot(
                    id = cmd.id,
                    title = cmd.title.ifBlank { "SONA" },
                    artist = cmd.artist,
                    album = cmd.album,
                    cover = safeCover,
                    type = cmd.type,
                    streamUrl = cmd.streamUrl,
                    isPlaying = true,
                    isFav = SonaBridgeBus.playback.isFav,
                    usingNativeAudio = true,
                    positionMs = cmd.startPositionMs,
                    durationMs = 0L
                )
                SonaBridgeBus.logAudioEvent("Exo", "Play(${cmd.type}:${cmd.id} @${cmd.startPositionMs}ms)")
                ensureForegroundBeforePlay(nativeTrack)
                requestNativeAudioFocus()
                player.volume = safeVol
                applyNativePlaybackParams(player, cmd.type)
                if (cmd.startPositionMs > 0L) {
                    player.setMediaItem(MediaItem.fromUri(cmd.streamUrl), cmd.startPositionMs)
                } else {
                    player.setMediaItem(MediaItem.fromUri(cmd.streamUrl))
                }
                player.prepare()
                player.play()
                pushNativeStateToAll(player, ended = false)
                mainHandler.removeCallbacks(progressTicker)
                mainHandler.postDelayed(progressTicker, 1000L)
            }
            is NativeAudioCommand.Pause -> {
                cancelPendingRetry()
                resumeOnFocusGain = false
                if (nativeModeActive) {
                    flushNativeMaxiProgress(player, forceDone = false, allowEarly = false)
                    player.pause()
                    pushNativeStateToAll(player, ended = false)
                }
            }
            is NativeAudioCommand.Resume -> {
                if (nativeModeActive) {
                    resumeOrReconnectNative(player)
                }
            }
            is NativeAudioCommand.Stop -> {
                stopExoInternal()
            }
            is NativeAudioCommand.Seek -> {
                if (nativeModeActive) {
                    val targetMs = cmd.positionMs.coerceAtLeast(0L)
                    player.seekTo(targetMs)
                    if (nativeTrack.type == "maxiflaix") {
                        SonaBridgeBus.recordNativeMaxiProgress(
                            context = applicationContext,
                            id = nativeTrack.id,
                            posMs = targetMs,
                            durMs = if (player.duration > 0L && player.duration != C.TIME_UNSET) player.duration else nativeTrack.durationMs,
                            forceDone = false,
                            allowEarlyOverwrite = true,
                            notifyWeb = false
                        )
                    }
                    pushNativeStateToAll(player, ended = false)
                }
            }
            is NativeAudioCommand.Volume -> {
                val safeVol = if (cmd.volume.isNaN()) 1.0f else cmd.volume.coerceIn(0f, 1f)
                lastNativeVolume = safeVol
                player.volume = safeVol
            }
            is NativeAudioCommand.SetDsp -> {
                sonaDspProcessor.updateConfig(
                    SonaDspAudioProcessor.DspConfig(
                        eqEnabled = cmd.eqEnabled,
                        eqDb = cmd.eqDb,
                        reverbWet = cmd.reverbWet,
                        reverbSize = cmd.reverbSize,
                        reverbPreset = cmd.reverbPreset,
                        is8D = cmd.is8D
                    )
                )
                lastNativeSpeed = if (cmd.speed.isNaN()) 1.0f else cmd.speed.coerceIn(0.75f, 1.25f)
                if (nativeModeActive) {
                    applyNativePlaybackParams(player, nativeTrack.type)
                }
            }
            is NativeAudioCommand.AudioRouteChanged -> {
                if (cmd.added && nativeModeActive && nativeTrack.isPlaying) {
                    player.volume = lastNativeVolume.coerceIn(0f, 1f)
                    if (!player.isPlaying && player.playWhenReady && player.playbackState == Player.STATE_IDLE) {
                        resumeOrReconnectNative(player)
                    }
                }
            }
        }
    }

    private fun applyNativePlaybackParams(player: ExoPlayer, trackType: String) {
        try {
            val isLive = trackType == "radio" || trackType == "hifi"
            val targetSpeed = if (isLive) 1.0f else lastNativeSpeed
            val targetPitch = lastNativeSpeed
            val cur = player.playbackParameters
            if (kotlin.math.abs(cur.speed - targetSpeed) > 0.008f || kotlin.math.abs(cur.pitch - targetPitch) > 0.008f) {
                player.playbackParameters = PlaybackParameters(targetSpeed, targetPitch)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopExoInternal() {
        cancelPendingRetry()
        noisyVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        noisyVerifyRunnable = null
        nativeRetryCount = 0
        focusReclaimCount = 0
        exoPlayer?.let { p ->
            if (nativeModeActive && nativeTrack.type == "maxiflaix") {
                flushNativeMaxiProgress(p, forceDone = false, allowEarly = false)
            }
        }
        nativeModeActive = false
        mainHandler.removeCallbacks(progressTicker)
        try {
            exoPlayer?.playWhenReady = false
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        } catch (_: Exception) {
        }
        // Release AudioFocus immediately so WebView / YouTube never competes with an idle ExoPlayer!
        abandonNativeAudioFocus()
    }

    private fun pushNativeStateToAll(player: ExoPlayer, ended: Boolean, isRoutineTick: Boolean = false) {
        val prevDur = nativeTrack.durationMs
        val dur = if (player.duration > 0L && player.duration != C.TIME_UNSET) player.duration else 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        val isBuffering = !ended && (retryingNative || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING))
        // Keep playing=true while actively buffering or auto-retrying so UI/Bluetooth never snap to Paused mid-load!
        val playing = (player.isPlaying || isBuffering) && !ended
        nativeTrack = nativeTrack.copy(
            isPlaying = playing,
            usingNativeAudio = true,
            positionMs = pos,
            durationMs = dur
        )

        if (nativeTrack.type == "maxiflaix" && nativeTrack.id.isNotBlank() && !ended) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastNativeMaxiSaveMs >= 15_000L && pos > 0L) {
                lastNativeMaxiSaveMs = nowMs
                val saveId = nativeTrack.id
                val fg = SonaBridgeBus.isActivityForeground
                serviceScope.launch {
                    SonaBridgeBus.recordNativeMaxiProgress(
                        context = applicationContext,
                        id = saveId,
                        posMs = pos,
                        durMs = dur,
                        forceDone = false,
                        allowEarlyOverwrite = false,
                        notifyWeb = fg
                    )
                }
            }
        }

        SonaBridgeBus.updatePlaybackDirect(nativeTrack)

        // Only push MediaSession / Notification updates on real state transitions, seeks, or when duration first resolves.
        // Android's MediaSession automatically interpolates elapsed playback position at 1.0x speed without 1Hz IPC spam.
        val durJustResolved = prevDur == 0L && dur > 0L
        if (!isRoutineTick || durJustResolved) {
            updateSessionAndNotification(
                nativeTrack,
                forceSessionSync = !isRoutineTick || durJustResolved,
                isBuffering = isBuffering
            )
        }

        if (SonaBridgeBus.isWebAttached()) {
            if (isRoutineTick) {
                if (SonaBridgeBus.isActivityForeground) {
                    SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.onNativeTick($pos,$dur)")
                }
            } else {
                val payload = JSONObject().apply {
                    put("id", nativeTrack.id)
                    put("type", nativeTrack.type)
                    put("title", nativeTrack.title)
                    put("artist", nativeTrack.artist)
                    put("album", nativeTrack.album)
                    put("cover", nativeTrack.cover)
                    put("streamUrl", nativeTrack.streamUrl)
                    put("isPlaying", playing)
                    put("buffering", isBuffering)
                    put("positionMs", pos)
                    put("durationMs", dur)
                    put("ended", ended)
                    put("userPicked", nativeTrackUserPicked)
                }.toString()
                val quoted = JSONObject.quote(payload)
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.onNativeState($quoted)")
            }
        }
    }

    private fun skipCurrentByMs(deltaMs: Long) {
        val player = exoPlayer
        if (nativeModeActive && player != null) {
            val dur = if (player.duration > 0L && player.duration != C.TIME_UNSET) player.duration else nativeTrack.durationMs
            val cur = player.currentPosition.coerceAtLeast(0L)
            val maxTarget = if (dur > 1000L) dur - 1000L else Long.MAX_VALUE
            val target = (cur + deltaMs).coerceIn(0L, maxTarget)
            player.seekTo(target)
            if (nativeTrack.type == "maxiflaix") {
                lastNativeMaxiSaveMs = System.currentTimeMillis()
                SonaBridgeBus.recordNativeMaxiProgress(
                    context = applicationContext,
                    id = nativeTrack.id,
                    posMs = target,
                    durMs = dur,
                    forceDone = false,
                    allowEarlyOverwrite = true,
                    notifyWeb = true
                )
            }
            pushNativeStateToAll(player, ended = false)
        } else if (SonaBridgeBus.isWebAttached()) {
            val deltaSec = deltaMs / 1000L
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.skipBy($deltaSec)")
        }
    }

    private fun playNativeEntryDirectly(entry: MediaEntry, queue: List<MediaEntry>, userPicked: Boolean = true) {
        if (entry.streamUrl.isBlank()) return
        nativeTrackUserPicked = userPicked
        nativeQueue = queue
        nativeQueueIdx = queue.indexOfFirst { it.id == entry.id }
        val resolvedType = entry.type.ifBlank { entry.kind }
        val resumeMs = if (resolvedType == "maxiflaix") {
            SonaBridgeBus.getMaxiResumePositionMs(entry.id)
        } else {
            0L
        }
        handleNativeCommand(
            NativeAudioCommand.Play(
                id = entry.id,
                type = resolvedType,
                title = entry.title,
                artist = entry.artist,
                album = entry.album,
                cover = entry.cover,
                streamUrl = entry.streamUrl,
                startPositionMs = resumeMs,
                volume = 1.0f
            )
        )
    }

    private fun skipNativeQueue(delta: Int) {
        if (nativeQueue.isEmpty()) {
            val radios = SonaBridgeBus.library.radios
            if (radios.isNotEmpty()) {
                nativeQueue = radios
                nativeQueueIdx = 0
            } else {
                return
            }
        }
        val nextIdx = (nativeQueueIdx + delta + nativeQueue.size) % nativeQueue.size
        val nextItem = nativeQueue.getOrNull(nextIdx) ?: return
        playNativeEntryDirectly(nextItem, nativeQueue, userPicked = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        return START_STICKY
    }

    override fun onDestroy() {
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        SonaBridgeBus.attachServiceListeners(null, null, null)
        SonaBridgeBus.attachCarPlaybackBridge(null, null)
        SonaBridgeBus.setMediaSessionToken(null)
        stopExoInternal()
        try { exoPlayer?.release() } catch (_: Exception) {}
        exoPlayer = null
        releaseWakeLock()
        mediaSession.isActive = false
        mediaSession.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun notifyAllTrees() {
        notifyChildrenChanged(ROOT_ID)
        notifyChildrenChanged(NODE_RECENT)
        notifyChildrenChanged(NODE_MAXIFLAIX)
        notifyChildrenChanged(NODE_RADIOS)
        notifyChildrenChanged(NODE_LISTS)
    }

    // ==================== ANDROID AUTO BROWSE TREE (4 TABS + LARGE COVER ART GRID!) ====================
    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        val extras = Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_GRID_ITEM)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_GRID_ITEM)
        }
        return BrowserRoot(ROOT_ID, extras)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        SonaBridgeBus.loadCachedLibrary(applicationContext)
        val lib = SonaBridgeBus.library
        val items = mutableListOf<MediaBrowserCompat.MediaItem>()

        when {
            parentId == ROOT_ID -> {
                items.add(makeBrowsable(NODE_RECENT, "Recientes", "Retoma al instante", SonaCatalog.tabIconUri("recent")))
                items.add(makeBrowsable(NODE_MAXIFLAIX, "MaxiFlaix", "Sesiones de 1 h", SonaCatalog.tabIconUri("maxiflaix")))
                items.add(makeBrowsable(NODE_RADIOS, "Radios", "24 emisoras FM y Hi-Fi", SonaCatalog.tabIconUri("radios")))
                items.add(makeBrowsable(NODE_LISTS, "Listas", "Tus playlists SONA", SonaCatalog.tabIconUri("lists")))
            }
            parentId == NODE_RECENT -> {
                val src = if (lib.recent.isNotEmpty()) lib.recent else lib.radios.take(10)
                src.forEach { items.add(makePlayable(it)) }
            }
            parentId == NODE_MAXIFLAIX -> {
                if (lib.maxiflaix.isNotEmpty()) {
                    SonaBridgeBus.getLatestInProgressMaxi()?.let { (ep, rec) ->
                        items.add(
                            makePlayable(
                                MediaEntry(
                                    kind = "maxiflaix",
                                    id = ep.id,
                                    type = "maxiflaix",
                                    title = "Continuar · ${SonaBridgeBus.formatDurationMinSec(rec.positionSec)}",
                                    artist = ep.title,
                                    cover = ep.cover.ifBlank { SonaCatalog.nodeArtUri("maxi_latest") },
                                    streamUrl = ep.streamUrl
                                )
                            )
                        )
                    }
                    items.add(
                        makePlayable(
                            MediaEntry(
                                kind = "maxiflaix",
                                id = "__latest__",
                                type = "maxiflaix",
                                title = "Última sesión 1h",
                                artist = lib.maxiflaix.first().title,
                                cover = SonaCatalog.nodeArtUri("maxi_latest"),
                                streamUrl = lib.maxiflaix.first().streamUrl
                            )
                        )
                    )
                    items.add(
                        makePlayable(
                            MediaEntry(
                                kind = "maxiflaix",
                                id = "__random__",
                                type = "maxiflaix",
                                title = "Aleatoria 1h",
                                artist = "Sesión sorpresa MaxiFlaix",
                                cover = SonaCatalog.nodeArtUri("maxi_random"),
                                streamUrl = lib.maxiflaix.random().streamUrl
                            )
                        )
                    )
                    lib.maxiflaix.take(24).forEach { ep ->
                        items.add(makePlayable(ep.copy(artist = SonaBridgeBus.getMaxiStatusSubtitle(ep))))
                    }
                } else {
                    // Refresh live MaxiFlaix immediately if empty
                    serviceScope.launch {
                        val eps = SonaCatalog.fetchLiveMaxiFlaix()
                        if (eps.isNotEmpty()) SonaBridgeBus.updateMaxiFlaixNative(eps)
                    }
                    SonaCatalog.findRadioById("es_flaix_fm")?.let { fl ->
                        items.add(
                            makePlayable(
                                MediaEntry("radio", fl.id, fl.type, fl.title, fl.artist, "Directo", SonaCatalog.radioArtUri(fl.id), fl.streamUrl)
                            )
                        )
                    }
                }
            }
            parentId == NODE_RADIOS -> {
                lib.radios.forEach { items.add(makePlayable(it)) }
            }
            parentId == NODE_LISTS -> {
                if (lib.playlists.isEmpty()) {
                    items.add(
                        makeBrowsable(
                            NODE_RADIOS,
                            "Importa tus listas en SONA",
                            "Abre SONA > Transferir para pasar listas de Chrome",
                            SonaCatalog.nodeArtUri("lists")
                        )
                    )
                } else {
                    lib.playlists.forEach { pl ->
                        items.add(
                            makeBrowsable(
                                "$PL_PREFIX${pl.id}",
                                pl.name,
                                "${pl.tracks.size} canciones",
                                resolveDisplayCover(pl.id, pl.cover.ifBlank { SonaCatalog.nodeArtUri("lists") }),
                                childPlayableStyle = CONTENT_STYLE_LIST_ITEM
                            )
                        )
                    }
                }
            }
            parentId.startsWith(PL_PREFIX) -> {
                val plId = parentId.removePrefix(PL_PREFIX)
                val pl = lib.playlists.firstOrNull { it.id == plId }
                pl?.tracks?.forEach { items.add(makePlayable(it)) }
            }
        }
        result.sendResult(items)
    }

    private fun makeBrowsable(
        id: String,
        title: String,
        subtitle: String,
        iconUri: String,
        childPlayableStyle: Int = CONTENT_STYLE_GRID_ITEM
    ): MediaBrowserCompat.MediaItem {
        val extras = Bundle().apply {
            putInt(CONTENT_STYLE_PLAYABLE_HINT, childPlayableStyle)
        }
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconUri(Uri.parse(iconUri))
            .setExtras(extras)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
    }

    private fun makePlayable(entry: MediaEntry): MediaBrowserCompat.MediaItem {
        val coverUri = resolveDisplayCover(entry.id, entry.cover)
        val builder = MediaDescriptionCompat.Builder()
            .setMediaId("${entry.kind}::${entry.id}")
            .setTitle(entry.title)
            .setSubtitle(entry.artist)
        if (coverUri.isNotBlank()) {
            builder.setIconUri(Uri.parse(coverUri))
        }
        return MediaBrowserCompat.MediaItem(builder.build(), MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    private fun resolveDisplayCover(id: String, rawCover: String): String {
        if (rawCover.startsWith("content://")) return rawCover
        if (rawCover.startsWith("http://") || rawCover.startsWith("https://")) {
            return if (SonaCatalog.isLetterboxedRemoteThumb(rawCover)) {
                SonaCatalog.squareProxyArtUri(rawCover)
            } else {
                rawCover
            }
        }
        if (SonaCatalog.findRadioById(id) != null) return SonaCatalog.radioArtUri(id)
        return SonaCatalog.nodeArtUri("recent")
    }

    // ==================== MEDIA SESSION CALLBACKS (CAR SCREEN · STEERING WHEEL · LOCKSCREEN · BLUETOOTH) ====================
    private fun currentCallerPkg(): String {
        return try {
            mediaSession.currentControllerInfo?.packageName.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun isTrustedUiCaller(pkg: String): Boolean {
        return pkg == "com.android.systemui" ||
            pkg == "com.google.android.projection.gearhead" ||
            pkg == "com.samsung.android.app.aodservice" ||
            pkg == packageName
    }

    private fun shouldBlockPhantomBtPause(trigger: String, callerPkg: String): Boolean {
        if (isTrustedUiCaller(callerPkg)) return false
        val now = SystemClock.elapsedRealtime()
        val sinceInAppPlay = now - SonaBridgeBus.lastInAppPlayElapsedMs
        if (SonaBridgeBus.lastInAppPlayElapsedMs > 0L && sinceInAppPlay in 0L..2600L) {
            SonaBridgeBus.logAudioEvent("BT", "Blocked phantom $trigger (pkg=${callerPkg.ifBlank { "bt" }}, +${sinceInAppPlay}ms)")
            return true
        }
        val sinceBtPlay = now - lastBtPlayElapsedMs
        if (lastBtPlayElapsedMs > 0L && sinceBtPlay in 0L..1600L) {
            SonaBridgeBus.logAudioEvent("BT", "Blocked oscillation $trigger (pkg=${callerPkg.ifBlank { "bt" }}, +${sinceBtPlay}ms)")
            return true
        }
        return false
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        @Suppress("DEPRECATION")
        override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
            val ke = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
            if (ke != null && ke.action == KeyEvent.ACTION_DOWN) {
                val code = ke.keyCode
                val caller = currentCallerPkg()
                val isPauseOrToggle = code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    code == KeyEvent.KEYCODE_HEADSETHOOK
                if (isPauseOrToggle) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMediaBtnElapsedMs < 350L) {
                        SonaBridgeBus.logAudioEvent("BT", "Debounced key=$code (pkg=$caller)")
                        return true // Drop duplicate Bluetooth earbud bounce
                    }
                    lastMediaBtnElapsedMs = now
                    val currentlyPlaying = if (nativeModeActive) {
                        exoPlayer?.let { it.isPlaying || it.playWhenReady } == true
                    } else {
                        SonaBridgeBus.isPlaying
                    }
                    if ((code == KeyEvent.KEYCODE_MEDIA_PAUSE || currentlyPlaying) &&
                        shouldBlockPhantomBtPause("key=$code", caller)
                    ) {
                        val snap = if (nativeModeActive) nativeTrack else SonaBridgeBus.playback
                        updateSessionAndNotification(snap, forceSessionSync = true)
                        return true
                    }
                }
            }
            return super.onMediaButtonEvent(mediaButtonEvent)
        }

        override fun onPlay() {
            val caller = currentCallerPkg()
            SonaBridgeBus.logAudioEvent("Session", "onPlay(pkg=${caller.ifBlank { "ext" }})")
            if (!isTrustedUiCaller(caller)) {
                lastBtPlayElapsedMs = SystemClock.elapsedRealtime()
            }
            val player = exoPlayer
            if (nativeModeActive && player != null) {
                val alreadyActive = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
                if (!alreadyActive) {
                    resumeOrReconnectNative(player)
                }
            } else if (SonaBridgeBus.isWebAttached()) {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.play()")
            } else {
                // Locked phone with nothing loaded -> instantly start Flaix FM or latest recent natively!
                val lib = SonaBridgeBus.library
                val firstDirect = lib.recent.firstOrNull { it.streamUrl.isNotBlank() }
                    ?: lib.radios.firstOrNull { it.id == "es_flaix_fm" }
                    ?: lib.radios.firstOrNull()
                if (firstDirect != null) playNativeEntryDirectly(firstDirect, lib.radios, userPicked = false)
            }
        }

        override fun onPause() {
            val caller = currentCallerPkg()
            if (shouldBlockPhantomBtPause("onPause", caller)) {
                val snap = if (nativeModeActive) nativeTrack else SonaBridgeBus.playback
                updateSessionAndNotification(snap, forceSessionSync = true)
                return
            }
            SonaBridgeBus.logAudioEvent("Session", "onPause(pkg=${caller.ifBlank { "ext" }})")
            val player = exoPlayer
            if (nativeModeActive && player != null) {
                cancelPendingRetry()
                resumeOnFocusGain = false
                flushNativeMaxiProgress(player, forceDone = false, allowEarly = false)
                player.pause()
                pushNativeStateToAll(player, ended = false)
            } else {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.pause()")
            }
        }

        override fun onSkipToNext() {
            if (SonaBridgeBus.isWebAttached()) {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.next()")
            } else if (nativeModeActive) {
                skipNativeQueue(1)
            }
        }

        override fun onSkipToPrevious() {
            if (SonaBridgeBus.isWebAttached()) {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.prev()")
            } else if (nativeModeActive) {
                skipNativeQueue(-1)
            }
        }

        override fun onRewind() {
            skipCurrentByMs(-SKIP_DELTA_MS)
        }

        override fun onFastForward() {
            skipCurrentByMs(SKIP_DELTA_MS)
        }

        override fun onSeekTo(pos: Long) {
            if (nativeModeActive) {
                val target = pos.coerceAtLeast(0L)
                exoPlayer?.seekTo(target)
                exoPlayer?.let { p ->
                    if (nativeTrack.type == "maxiflaix") {
                        SonaBridgeBus.recordNativeMaxiProgress(
                            context = applicationContext,
                            id = nativeTrack.id,
                            posMs = target,
                            durMs = if (p.duration > 0L && p.duration != C.TIME_UNSET) p.duration else nativeTrack.durationMs,
                            forceDone = false,
                            allowEarlyOverwrite = true,
                            notifyWeb = true
                        )
                    }
                    pushNativeStateToAll(p, ended = false)
                }
            } else {
                SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.seekTo($pos)")
            }
        }

        override fun onStop() {
            stopExoInternal()
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.pause()")
            releaseWakeLock()
            stopForegroundCompat()
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                CUSTOM_ACTION_REWIND_30 -> skipCurrentByMs(-SKIP_DELTA_MS)
                CUSTOM_ACTION_FORWARD_30 -> skipCurrentByMs(SKIP_DELTA_MS)
                CUSTOM_ACTION_FAV -> {
                    SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.toggleFav()")
                }
                CUSTOM_ACTION_RANDOM_MAXI -> {
                    val eps = SonaBridgeBus.library.maxiflaix
                    if (eps.isNotEmpty()) {
                        val pick = eps.random()
                        playNativeEntryDirectly(pick, eps)
                    } else {
                        SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.playRandomMaxi()")
                    }
                }
            }
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            val raw = mediaId ?: return
            val parts = raw.split("::", limit = 2)
            if (parts.size != 2) return
            playByKindAndId(parts[0], parts[1])
        }
    }

    private fun playByKindAndId(kind: String, id: String) {
        val lib = SonaBridgeBus.library

        // 1. Direct native ExoPlayer playback for Radios & MaxiFlaix (works 100% even with phone locked!)
        if (kind == "maxiflaix") {
            val target = when (id) {
                "__latest__" -> lib.maxiflaix.firstOrNull()
                "__random__" -> lib.maxiflaix.randomOrNull()
                else -> lib.maxiflaix.firstOrNull { it.id == id }
            }
            if (target != null && target.streamUrl.isNotBlank()) {
                playNativeEntryDirectly(target, lib.maxiflaix)
                return
            }
        }
        if (kind == "radio") {
            val st = lib.radios.firstOrNull { it.id == id }
            if (st != null && st.streamUrl.isNotBlank()) {
                playNativeEntryDirectly(st, lib.radios)
                return
            }
        }
        if (kind == "recent") {
            val rec = lib.recent.firstOrNull { it.id == id }
            if (rec != null && rec.streamUrl.isNotBlank()) {
                playNativeEntryDirectly(rec, lib.recent.filter { it.streamUrl.isNotBlank() })
                return
            }
        }

        // 2. YouTube / Playlist tracks -> stop ExoPlayer, promote foreground service & dispatch to SONA WebView
        val matchedEntry = lib.recent.firstOrNull { it.id == id }
            ?: lib.playlists.asSequence().flatMap { it.tracks.asSequence() }.firstOrNull { it.id == id }

        stopExoInternal()

        if (!SonaBridgeBus.isWebAttached()) {
            SonaBridgeBus.logAudioEvent("CarYT", "WebView detached for $kind::$id")
            val errSnap = PlaybackSnapshot(
                id = id,
                title = matchedEntry?.title ?: "SONA",
                artist = matchedEntry?.artist ?: "Abre SONA en el móvil",
                album = matchedEntry?.album ?: "YouTube",
                cover = matchedEntry?.cover ?: "",
                type = "youtube",
                isPlaying = false,
                usingNativeAudio = false
            )
            updateSessionAndNotification(errSnap, forceSessionSync = true, isBuffering = false)
            mediaSession.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setState(PlaybackStateCompat.STATE_ERROR, 0L, 0.0f)
                    .setErrorMessage(
                        PlaybackStateCompat.ERROR_CODE_APP_ERROR,
                        "Abre SONA en el móvil una vez para activar canciones de YouTube (MaxiFlaix y Radios suenan siempre)"
                    )
                    .build()
            )
            return
        }

        SonaBridgeBus.markInAppPlayIntent("car_yt")
        val pendingSnap = PlaybackSnapshot(
            id = id,
            title = matchedEntry?.title ?: "Cargando...",
            artist = matchedEntry?.artist ?: "SONA",
            album = matchedEntry?.album ?: "",
            cover = matchedEntry?.cover ?: "",
            type = "youtube",
            isPlaying = true,
            usingNativeAudio = false
        )
        // Promote foreground service FIRST so Android 15 allows background WebView AudioFocus!
        ensureForegroundBeforePlay(pendingSnap)
        updateSessionAndNotification(pendingSnap, forceSessionSync = true, isBuffering = true)

        val kindJs = JSONObject.quote(kind)
        val idJs = JSONObject.quote(id)
        mainHandler.postDelayed({
            SonaBridgeBus.dispatchJsCommand(
                "window.SonaWebBridge && window.SonaWebBridge.playById($kindJs, $idJs)"
            )
        }, 120L)
    }

    // ==================== NOTIFICATION & MEDIA SESSION METADATA ====================
    private fun updateSessionAndNotification(
        snap: PlaybackSnapshot,
        forceSessionSync: Boolean = true,
        isBuffering: Boolean = false
    ) {
        val isSeekable = snap.type == "maxiflaix" || snap.type == "audius" || snap.type == "youtube" || snap.durationMs > 0L
        val sessionSig = "${snap.id}|${snap.isPlaying}|$isBuffering|${snap.isFav}|$isSeekable|${snap.durationMs}"
        if (forceSessionSync || sessionSig != lastSessionSig) {
            lastSessionSig = sessionSig
            var actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_STOP
            if (isSeekable) {
                actions = actions or
                    PlaybackStateCompat.ACTION_SEEK_TO or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_FAST_FORWARD
            }

            val pbState = when {
                isBuffering -> PlaybackStateCompat.STATE_BUFFERING
                snap.isPlaying -> PlaybackStateCompat.STATE_PLAYING
                else -> PlaybackStateCompat.STATE_PAUSED
            }
            val rewind30Action = PlaybackStateCompat.CustomAction.Builder(
                CUSTOM_ACTION_REWIND_30,
                "Retroceder 30 s",
                R.drawable.ic_aa_replay_30
            ).build()
            val forward30Action = PlaybackStateCompat.CustomAction.Builder(
                CUSTOM_ACTION_FORWARD_30,
                "Avanzar 30 s",
                R.drawable.ic_aa_forward_30
            ).build()
            val favAction = PlaybackStateCompat.CustomAction.Builder(
                CUSTOM_ACTION_FAV,
                if (snap.isFav) "Quitar favorito" else "Favorito",
                if (snap.isFav) R.drawable.ic_aa_heart_on else R.drawable.ic_aa_heart_off
            ).build()
            val randomMaxiAction = PlaybackStateCompat.CustomAction.Builder(
                CUSTOM_ACTION_RANDOM_MAXI,
                "MaxiFlaix aleatoria",
                R.drawable.ic_aa_random
            ).build()

            val stateBuilder = PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(pbState, snap.positionMs, if (snap.isPlaying && !isBuffering) 1.0f else 0.0f)

            if (isSeekable) {
                // Put -30s and +30s first so Android Auto displays them right on the main Now Playing transport bar!
                stateBuilder.addCustomAction(rewind30Action)
                stateBuilder.addCustomAction(forward30Action)
            }
            stateBuilder.addCustomAction(favAction)
            stateBuilder.addCustomAction(randomMaxiAction)

            mediaSession.setPlaybackState(stateBuilder.build())
        }

        val resolvedCover = resolveDisplayCover(snap.id, snap.cover)
        val artBmp = if (resolvedCover == cachedArtUrl) cachedArtBitmap else null
        val metaSig = "${snap.id}|${snap.title}|${snap.artist}|${snap.album}|${snap.durationMs}|$resolvedCover|${artBmp != null}"
        if (metaSig != lastMetaSig) {
            lastMetaSig = metaSig
            applyMetadata(snap, resolvedCover, artBmp)
        }

        if (resolvedCover.isNotBlank() && resolvedCover != cachedArtUrl && resolvedCover != inFlightArtUrl) {
            val urlToFetch = resolvedCover
            inFlightArtUrl = urlToFetch
            serviceScope.launch {
                try {
                    val bmp = fetchCoverBitmap(urlToFetch)
                    if (bmp != null) {
                        mainHandler.post {
                            cachedArtUrl = urlToFetch
                            cachedArtBitmap = bmp
                            val latest = if (nativeModeActive) nativeTrack else SonaBridgeBus.playback
                            val latestCover = resolveDisplayCover(latest.id, latest.cover)
                            if (latestCover == urlToFetch) {
                                lastMetaSig = "${latest.id}|${latest.title}|${latest.artist}|${latest.album}|${latest.durationMs}|$urlToFetch|true"
                                applyMetadata(latest, urlToFetch, bmp)
                                if (latest.isPlaying || isForegroundActive) {
                                    postOrUpdateNotification(latest, bmp)
                                    lastNotifSig = "${latest.id}|${latest.title}|${latest.artist}|${latest.album}|${latest.isPlaying}|$urlToFetch|true|$isForegroundActive"
                                }
                            }
                        }
                    }
                } finally {
                    mainHandler.post {
                        if (inFlightArtUrl == urlToFetch) inFlightArtUrl = ""
                    }
                }
            }
        }

        val notifSig = "${snap.id}|${snap.title}|${snap.artist}|${snap.album}|${snap.isPlaying}|$resolvedCover|${artBmp != null}|$isForegroundActive"
        if (snap.isPlaying) {
            acquireWakeLock()
            if (!isForegroundActive || notifSig != lastNotifSig) {
                postOrUpdateNotification(snap, artBmp)
                lastNotifSig = "${snap.id}|${snap.title}|${snap.artist}|${snap.album}|${snap.isPlaying}|$resolvedCover|${artBmp != null}|$isForegroundActive"
            }
        } else {
            releaseWakeLock()
            if (isForegroundActive && notifSig != lastNotifSig) {
                postOrUpdateNotification(snap, artBmp)
                lastNotifSig = notifSig
            }
        }
    }

    private fun applyMetadata(snap: PlaybackSnapshot, coverUri: String, art: Bitmap?) {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, snap.id)
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, snap.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, snap.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, snap.album.ifBlank { "SONA" })
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, snap.durationMs)
        if (coverUri.isNotBlank()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, coverUri)
            builder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, coverUri)
        }
        if (art != null) {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, art)
        }
        mediaSession.setMetadata(builder.build())
    }

    private fun postOrUpdateNotification(snap: PlaybackSnapshot, art: Bitmap?) {
        val notif = buildNotification(snap, art)
        if (snap.isPlaying && !isForegroundActive) {
            try {
                val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID, notif, fgType)
                isForegroundActive = true
            } catch (_: Exception) {
            }
        } else {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun buildNotification(snap: PlaybackSnapshot, art: Bitmap?): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevAction = NotificationCompat.Action(
            android.R.drawable.ic_media_previous,
            "Anterior",
            MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
        )
        val playPauseAction = if (snap.isPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                "Pausar",
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PAUSE)
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                "Reproducir",
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY)
            )
        }
        val nextAction = NotificationCompat.Action(
            android.R.drawable.ic_media_next,
            "Siguiente",
            MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT)
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sona)
            .setContentTitle(snap.title)
            .setContentText(snap.artist)
            .setSubText(snap.album.ifBlank { "SONA" })
            .setLargeIcon(art)
            .setContentIntent(openIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(snap.isPlaying)
            .setOnlyAlertOnce(true)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .setStyle(
                MediaNotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Reproducción de SONA",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Controles multimedia de SONA y Android Auto"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun fetchCoverBitmap(uriStr: String): Bitmap? {
        return try {
            val raw = if (uriStr.startsWith("content://")) {
                contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            } else {
                val conn = (URL(uriStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                }
                conn.inputStream.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            } ?: return null
            SonaArtProvider.cropCleanSquare(
                raw,
                512,
                isYtThumb = SonaCatalog.isLetterboxedRemoteThumb(uriStr)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun stopForegroundCompat() {
        if (isForegroundActive) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForegroundActive = false
        }
        lastNotifSig = ""
    }
}
