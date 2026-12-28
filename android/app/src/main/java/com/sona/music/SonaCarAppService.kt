package com.sona.music

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.support.v4.media.session.MediaSessionCompat
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.SessionInfo
import androidx.car.app.media.MediaPlaybackManager
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * Official Jetpack Car App Library (1.8 / 1.9) Templated Media Service for Android Auto.
 * Coexists safely with SonaMediaService (MediaBrowserServiceCompat fallback).
 */
class SonaCarAppService : CarAppService() {

    companion object {
        const val ACTION_SHOW_MEDIA_PLAYBACK = "androidx.car.app.media.action.SHOW_MEDIA_PLAYBACK"
    }

    override fun createHostValidator(): HostValidator {
        return if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun getCarAppThemeSource(): Int = THEME_SOURCE_APP

    override fun onCreateSession(sessionInfo: SessionInfo): Session = SonaCarSession()

    private class SonaCarSession : Session() {
        private var tokenRegistered = false
        private val tokenListener: (MediaSessionCompat.Token) -> Unit = { token ->
            registerTokenSafely(token)
        }

        init {
            lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_CREATE -> {
                            SonaBridgeBus.loadCachedLibrary(carContext.applicationContext)
                            try {
                                carContext.startService(Intent(carContext, SonaMediaService::class.java))
                            } catch (_: Exception) {
                            }
                            SonaBridgeBus.addTokenListener(tokenListener)
                            SonaBridgeBus.mediaSessionToken?.let { registerTokenSafely(it) }
                        }
                        Lifecycle.Event.ON_DESTROY -> {
                            SonaBridgeBus.removeTokenListener(tokenListener)
                        }
                        else -> Unit
                    }
                }
            )
        }

        private fun registerTokenSafely(token: MediaSessionCompat.Token) {
            if (tokenRegistered) return
            try {
                val mgr = carContext.getCarService(CarContext.MEDIA_PLAYBACK_SERVICE) as MediaPlaybackManager
                mgr.registerMediaPlaybackToken(token)
                tokenRegistered = true
            } catch (_: Exception) {
            }
        }

        override fun onCreateScreen(intent: Intent): Screen {
            val home = SonaCarHomeScreen(carContext)
            if (intent.action == ACTION_SHOW_MEDIA_PLAYBACK) {
                carContext.getCarService(ScreenManager::class.java).push(home)
                return SonaCarNowPlayingScreen(carContext)
            }
            return home
        }

        override fun onNewIntent(intent: Intent) {
            super.onNewIntent(intent)
            if (intent.action == ACTION_SHOW_MEDIA_PLAYBACK) {
                val sm = carContext.getCarService(ScreenManager::class.java)
                if (sm.top !is SonaCarNowPlayingScreen) {
                    sm.push(SonaCarNowPlayingScreen(carContext))
                }
            }
        }
    }
}
