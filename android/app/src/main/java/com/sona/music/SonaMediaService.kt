package com.sona.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media.session.MediaButtonReceiver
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
    }

    private lateinit var mediaSession: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var cachedArtUrl: String = ""
    private var cachedArtBitmap: Bitmap? = null
    private var isForegroundActive = false

    override fun onCreate() {
        super.onCreate()
        SonaBridgeBus.loadCachedLibrary(applicationContext)
        createNotificationChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SONA::PlaybackWakeLock").apply {
            setReferenceCounted(false)
        }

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

        SonaBridgeBus.attachServiceListeners(
            onPlayback = { snap -> updateSessionAndNotification(snap) },
            onLibrary = {
                notifyChildrenChanged(ROOT_ID)
                notifyChildrenChanged(NODE_RECENT)
                notifyChildrenChanged(NODE_MAXIFLAIX)
                notifyChildrenChanged(NODE_RADIOS)
            }
        )
        updateSessionAndNotification(SonaBridgeBus.playback)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        return START_STICKY
    }

    override fun onDestroy() {
        SonaBridgeBus.attachServiceListeners(null, null)
        releaseWakeLock()
        mediaSession.isActive = false
        mediaSession.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        val extras = Bundle().apply {
            putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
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

        when (parentId) {
            ROOT_ID -> {
                items.add(makeBrowsable(NODE_RECENT, "Recientes", "Retoma lo último escuchado"))
                items.add(makeBrowsable(NODE_MAXIFLAIX, "MaxiFlaix", "Sesiones semanales de 1 h"))
                items.add(makeBrowsable(NODE_RADIOS, "Radios", "24 emisoras FM y Hi-Fi"))
            }
            NODE_RECENT -> {
                val src = if (lib.recent.isNotEmpty()) lib.recent else lib.radios.take(8)
                src.forEach { items.add(makePlayable(it)) }
            }
            NODE_MAXIFLAIX -> {
                lib.maxiflaix.forEach { items.add(makePlayable(it)) }
            }
            NODE_RADIOS -> {
                lib.radios.forEach { items.add(makePlayable(it)) }
            }
        }
        result.sendResult(items)
    }

    private fun makeBrowsable(id: String, title: String, subtitle: String): MediaBrowserCompat.MediaItem {
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
    }

    private fun makePlayable(entry: MediaEntry): MediaBrowserCompat.MediaItem {
        val builder = MediaDescriptionCompat.Builder()
            .setMediaId("${entry.kind}::${entry.id}")
            .setTitle(entry.title)
            .setSubtitle(entry.artist)
        if (entry.cover.startsWith("http://") || entry.cover.startsWith("https://")) {
            builder.setIconUri(Uri.parse(entry.cover))
        }
        return MediaBrowserCompat.MediaItem(builder.build(), MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.play()")
        }

        override fun onPause() {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.pause()")
        }

        override fun onSkipToNext() {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.next()")
        }

        override fun onSkipToPrevious() {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.prev()")
        }

        override fun onSeekTo(pos: Long) {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.seekTo($pos)")
        }

        override fun onStop() {
            SonaBridgeBus.dispatchJsCommand("window.SonaWebBridge && window.SonaWebBridge.pause()")
            releaseWakeLock()
            stopForegroundCompat()
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            val raw = mediaId ?: return
            val parts = raw.split("::", limit = 2)
            if (parts.size == 2) {
                val kindJs = JSONObject.quote(parts[0])
                val idJs = JSONObject.quote(parts[1])
                SonaBridgeBus.dispatchJsCommand(
                    "window.SonaWebBridge && window.SonaWebBridge.playById($kindJs, $idJs)"
                )
            }
        }
    }

    private fun updateSessionAndNotification(snap: PlaybackSnapshot) {
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP

        val pbState = if (snap.isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(pbState, snap.positionMs, if (snap.isPlaying) 1.0f else 0.0f)
                .build()
        )

        val artBmp = if (snap.cover == cachedArtUrl) cachedArtBitmap else null
        applyMetadata(snap, artBmp)

        if (snap.cover.startsWith("http") && snap.cover != cachedArtUrl) {
            val urlToFetch = snap.cover
            serviceScope.launch {
                val bmp = fetchCoverBitmap(urlToFetch)
                if (bmp != null) {
                    cachedArtUrl = urlToFetch
                    cachedArtBitmap = bmp
                    applyMetadata(SonaBridgeBus.playback, bmp)
                    postOrUpdateNotification(SonaBridgeBus.playback, bmp)
                }
            }
        }

        if (snap.isPlaying) {
            acquireWakeLock()
            postOrUpdateNotification(snap, artBmp)
        } else {
            releaseWakeLock()
            if (isForegroundActive) {
                postOrUpdateNotification(snap, artBmp)
            }
        }
    }

    private fun applyMetadata(snap: PlaybackSnapshot, art: Bitmap?) {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, snap.id)
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, snap.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, snap.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, snap.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, snap.durationMs)
        if (snap.cover.startsWith("http")) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, snap.cover)
        }
        if (art != null) {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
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
                description = "Controles multimedia de SONA y coche"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun fetchCoverBitmap(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
            }
            conn.inputStream.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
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
    }
}
