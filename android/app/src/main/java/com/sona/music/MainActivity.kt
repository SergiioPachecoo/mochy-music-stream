package com.sona.music

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SONA_WEB_BASE = "https://sergiiopachecoo.github.io/mochy-music-stream/"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: SonaWebView
    private var customFullscreenView: View? = null
    private var customFullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var filePathCallback: android.webkit.ValueCallback<Array<Uri>>? = null
    private var initialUpdateChecked = false
    private var isWebPageReady = false
    private var isImmersiveBars = false
    private var nativeIntroView: SonaIntroView? = null
    private var isNativeIntroMinElapsed = false
    private var isNativeIntroDismissing = false
    private var introMinRunnable: Runnable? = null
    private var introMaxRunnable: Runnable? = null
    private var pendingAuthTokens: Pair<String, String>? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioRouteReady = false
    private var routeNotifyRunnable: Runnable? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        private fun isHeadphoneOrBt(devices: Array<out AudioDeviceInfo>?): Boolean {
            if (devices == null) return false
            return devices.any { d ->
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        }

        private fun scheduleNotify(added: Boolean) {
            if (!audioRouteReady) return
            SonaBridgeBus.logAudioEvent("Route", if (added) "Headphone/BT added" else "Headphone/BT removed")
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.AudioRouteChanged(added))
            if (!isWebPageReady) return
            routeNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                webView.evaluateJavascript(
                    "window.SonaWebBridge && window.SonaWebBridge.onAudioRouteChanged($added)",
                    null
                )
            }
            routeNotifyRunnable = r
            mainHandler.postDelayed(r, 280L)
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (isHeadphoneOrBt(addedDevices)) scheduleNotify(true)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (isHeadphoneOrBt(removedDevices)) scheduleNotify(false)
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Handled gracefully */ }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = filePathCallback
        filePathCallback = null
        cb?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC

        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#08090F")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#08090F")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#08090F"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            if (isImmersiveBars) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val sys = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            }
            insets
        }

        val skipNativeIntro = intent?.getBooleanExtra("open_drive", false) == true ||
            intent?.data?.scheme == "sona"

        var engineBooted = false
        val bootEngineOnce = Runnable {
            if (engineBooted || isFinishing || isDestroyed) return@Runnable
            engineBooted = true
            initEngineAndWebView()
        }

        if (!skipNativeIntro) {
            val intro = SonaIntroView(
                context = this,
                onFirstFrameDrawn = { bootEngineOnce.run() },
                onTapSkip = {
                    isNativeIntroMinElapsed = true
                    if (isWebPageReady) {
                        dismissNativeIntro()
                    }
                }
            )
            nativeIntroView = intro
            rootContainer.addView(
                intro,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            val minDurationMs = if (android.animation.ValueAnimator.areAnimatorsEnabled()) 1700L else 650L
            val minR = Runnable {
                isNativeIntroMinElapsed = true
                maybeDismissNativeIntro()
            }
            val maxR = Runnable {
                dismissNativeIntro()
            }
            introMinRunnable = minR
            introMaxRunnable = maxR
            mainHandler.postDelayed(minR, minDurationMs)
            mainHandler.postDelayed(maxR, 2900L)
        }

        setContentView(rootContainer)
        ViewCompat.requestApplyInsets(rootContainer)
        setupBackNavigation()

        if (skipNativeIntro) {
            bootEngineOnce.run()
        } else {
            // Fallback guarantee in case Activity starts off-screen before first vsync
            mainHandler.postDelayed(bootEngineOnce, 90L)
        }
    }

    private fun initEngineAndWebView() {
        webView = SonaWebView(this).apply {
            setBackgroundColor(Color.parseColor("#08090F"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        // Insert underneath SonaIntroView (index 0) so native 120Hz intro stays seamlessly on top
        rootContainer.addView(webView, 0)

        requestNotificationsIfNeeded()
        startMediaService()
        configureWebView()

        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            mainHandler.postDelayed({ audioRouteReady = true }, 1200L)
        } catch (_: Exception) {
        }

        SonaBridgeBus.attachWebDispatcher { jsCall ->
            runOnUiThread {
                if (!::webView.isInitialized) return@runOnUiThread
                if (!SonaBridgeBus.isActivityForeground) {
                    webView.wakeForBackgroundMedia()
                }
                webView.evaluateJavascript(jsCall, null)
            }
        }

        loadFreshSonaApp()
        handleAuthIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
    }

    private fun handleAuthIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "sona" || uri.host != "auth") return
        val rawParams = uri.encodedFragment ?: uri.encodedQuery ?: return
        val map = mutableMapOf<String, String>()
        for (pair in rawParams.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        val idToken = map["id_token"].orEmpty()
        val accessToken = map["access_token"].orEmpty()
        if (idToken.isNotBlank() || accessToken.isNotBlank()) {
            deliverAuthTokensToWeb(idToken, accessToken)
        }
    }

    private fun deliverAuthTokensToWeb(idToken: String, accessToken: String) {
        if (!isWebPageReady || !::webView.isInitialized) {
            pendingAuthTokens = Pair(idToken, accessToken)
            return
        }
        val idJs = JSONObject.quote(idToken)
        val accJs = JSONObject.quote(accessToken)
        runOnUiThread {
            webView.evaluateJavascript(
                "window.SonaWebBridge && window.SonaWebBridge.completeNativeGoogleSignIn($idJs, $accJs)",
                null
            )
        }
    }

    private fun startMediaService() {
        try {
            startService(Intent(this, SonaMediaService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowContentAccess = true
        settings.allowFileAccess = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        // Prevent Android/Samsung system font-size scaling (110%-125%) from overflowing fixed UI cards & pills
        settings.textZoom = 100
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.userAgentString = settings.userAgentString.replace("; wv)", ")")

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(SonaJsInterface(), "SonaAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.startsWith(SONA_WEB_BASE) == true) {
                    isWebPageReady = true
                    maybeDismissNativeIntro()
                    pendingAuthTokens?.let { (idTok, accTok) ->
                        pendingAuthTokens = null
                        deliverAuthTokensToWeb(idTok, accTok)
                    }
                    if (!initialUpdateChecked) {
                        initialUpdateChecked = true
                        checkApkUpdate(manual = false)
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host?.lowercase() ?: return false
                val keepInside = host.endsWith("github.io") ||
                    host.endsWith("youtube.com") ||
                    host.endsWith("youtube-nocookie.com") ||
                    host.endsWith("youtu.be") ||
                    host.endsWith("google.com") ||
                    host.endsWith("firebaseapp.com") ||
                    host.endsWith("googleapis.com")
                if (keepInside) return false

                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    dismissNativeIntro()
                    val retryHtml = """
                        <!DOCTYPE html>
                        <html lang="es">
                        <head><meta name="viewport" content="width=device-width,initial-scale=1"/></head>
                        <body style="margin:0;height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;background:#08090f;color:#fff;font-family:system-ui,sans-serif;text-align:center;padding:24px;">
                          <div style="font-size:28px;font-weight:800;letter-spacing:0.12em;margin-bottom:10px;">SONA</div>
                          <p style="color:#a1a1b5;font-size:14px;max-width:290px;margin:0 0 24px;">Sin conexión a internet para cargar el catálogo. Comprueba tu red e inténtalo de nuevo.</p>
                          <button onclick="location.href='$SONA_WEB_BASE?app=android'" style="background:#dfd9fa;color:#111119;border:0;border-radius:999px;padding:12px 28px;font-weight:700;font-size:14px;">Reintentar</button>
                        </body>
                        </html>
                    """.trimIndent()
                    view?.loadDataWithBaseURL(SONA_WEB_BASE, retryHtml, "text/html", "UTF-8", null)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customFullscreenView?.let { rootContainer.removeView(it) }
                customFullscreenView = view
                customFullscreenCallback = callback
                rootContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                setImmersiveSystemBars(true)
            }

            override fun onHideCustomView() {
                customFullscreenView?.let { rootContainer.removeView(it) }
                customFullscreenView = null
                customFullscreenCallback?.onCustomViewHidden()
                customFullscreenCallback = null
                setImmersiveSystemBars(false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    fileChooserLauncher.launch(arrayOf("*/*"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }
    }

    private fun loadFreshSonaApp() {
        isWebPageReady = false
        // Keep HTTP disk cache intact (ETag / 304 revalidation) so warm launches open almost instantly
        // while still picking up newly pushed index.html updates automatically.
        val carParam = if (intent?.getBooleanExtra("open_drive", false) == true) "&car=1" else ""
        val introParam = if (nativeIntroView != null) "&nativeIntro=1" else ""
        webView.loadUrl("${SONA_WEB_BASE}?app=android${carParam}${introParam}")
    }

    private fun maybeDismissNativeIntro() {
        if (isNativeIntroMinElapsed && isWebPageReady) {
            dismissNativeIntro()
        }
    }

    private fun dismissNativeIntro() {
        val intro = nativeIntroView ?: return
        if (isNativeIntroDismissing) return
        isNativeIntroDismissing = true
        introMinRunnable?.let { mainHandler.removeCallbacks(it) }
        introMaxRunnable?.let { mainHandler.removeCallbacks(it) }
        introMinRunnable = null
        introMaxRunnable = null
        intro.dismissSmoothly {
            rootContainer.removeView(intro)
            if (nativeIntroView === intro) {
                nativeIntroView = null
            }
        }
    }

    override fun onResume() {
        super.onResume()
        SonaBridgeBus.isActivityForeground = true
        if (isWebPageReady && SonaBridgeBus.playback.usingNativeAudio) {
            val snap = SonaBridgeBus.playback
            val payload = JSONObject().apply {
                put("id", snap.id)
                put("type", snap.type)
                put("title", snap.title)
                put("artist", snap.artist)
                put("album", snap.album)
                put("cover", snap.cover)
                put("streamUrl", snap.streamUrl)
                put("isPlaying", snap.isPlaying)
                put("positionMs", snap.positionMs)
                put("durationMs", snap.durationMs)
                put("ended", false)
            }.toString()
            val quoted = JSONObject.quote(payload)
            webView.evaluateJavascript("window.SonaWebBridge && window.SonaWebBridge.onNativeState($quoted)", null)
        }
    }

    override fun onPause() {
        SonaBridgeBus.isActivityForeground = false
        super.onPause()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!::webView.isInitialized) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    return
                }
                if (customFullscreenView != null) {
                    webView.webChromeClient?.onHideCustomView()
                    return
                }
                webView.evaluateJavascript(
                    "(window.SonaWebBridge && window.SonaWebBridge.handleBack()) ? '1' : '0'"
                ) { res ->
                    if (res != "\"1\"" && res != "1") {
                        if (SonaBridgeBus.isPlaying) {
                            moveTaskToBack(true)
                        } else {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            }
        })
    }

    private fun setImmersiveSystemBars(immersive: Boolean) {
        isImmersiveBars = immersive
        val controller = WindowInsetsControllerCompat(window, rootContainer)
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun checkApkUpdate(manual: Boolean) {
        if (!::webView.isInitialized) return
        uiScope.launch {
            val rel = AppUpdater.checkLatestRelease()
            if (rel != null) {
                val verJs = JSONObject.quote(rel.version)
                val urlJs = JSONObject.quote(rel.downloadUrl)
                val notesJs = JSONObject.quote(rel.notes)
                webView.evaluateJavascript(
                    "window.SonaWebBridge && window.SonaWebBridge.onUpdateAvailable($verJs, $urlJs, $notesJs)",
                    null
                )
            } else if (manual) {
                Toast.makeText(
                    this@MainActivity,
                    "SONA v${BuildConfig.VERSION_NAME} ya está al día",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.keepAliveInBackground = false
        }
        introMinRunnable?.let { mainHandler.removeCallbacks(it) }
        introMaxRunnable?.let { mainHandler.removeCallbacks(it) }
        nativeIntroView?.stopAnimation()
        routeNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        SonaBridgeBus.isActivityForeground = false
        SonaBridgeBus.attachWebDispatcher(null)
        uiScope.cancel()
        super.onDestroy()
    }

    inner class SonaJsInterface {
        @JavascriptInterface
        fun getAppVersion(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun markUserPlayIntent(source: String) {
            SonaBridgeBus.markInAppPlayIntent(source.ifBlank { "web_tap" })
        }

        @JavascriptInterface
        fun logAudioEvent(source: String, detail: String) {
            SonaBridgeBus.logAudioEvent(source.ifBlank { "Web" }, detail)
        }

        @JavascriptInterface
        fun getAudioDiagnostics(): String = SonaBridgeBus.getAudioDiagLogJson()

        @JavascriptInterface
        fun clearAudioDiagnostics() {
            SonaBridgeBus.clearAudioDiagLog()
        }

        @JavascriptInterface
        fun startGoogleSignIn() {
            runOnUiThread {
                val authUri = Uri.parse("${SONA_WEB_BASE}?nativeAuth=1&v=${System.currentTimeMillis() / 15000L}")
                try {
                    val colorParams = CustomTabColorSchemeParams.Builder()
                        .setToolbarColor(Color.parseColor("#08090F"))
                        .build()
                    val customTabsIntent = CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .setDefaultColorSchemeParams(colorParams)
                        .build()
                    customTabsIntent.launchUrl(this@MainActivity, authUri)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, authUri))
                    } catch (_: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            "No se encontró un navegador para abrir Google Sign-In",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun syncPlayback(jsonStr: String) {
            SonaBridgeBus.updatePlaybackFromJson(jsonStr)
        }

        @JavascriptInterface
        fun syncLibrary(jsonStr: String) {
            SonaBridgeBus.updateLibraryFromJson(applicationContext, jsonStr)
        }

        @JavascriptInterface
        fun syncMaxiProgress(jsonStr: String) {
            SonaBridgeBus.mergeMaxiProgressFromJson(applicationContext, jsonStr)
        }

        @JavascriptInterface
        fun getNativeMaxiProgress(): String {
            return SonaBridgeBus.getMaxiProgressJson(applicationContext)
        }

        @JavascriptInterface
        fun playNativeStream(jsonStr: String) {
            try {
                startMediaService()
                val o = JSONObject(jsonStr)
                val streamUrl = o.optString("streamUrl", "")
                if (streamUrl.isBlank()) return
                SonaBridgeBus.markInAppPlayIntent("native_play_${o.optString("type", "radio")}")
                SonaBridgeBus.sendNativeAudioCommand(
                    NativeAudioCommand.Play(
                        id = o.optString("id", ""),
                        type = o.optString("type", "radio"),
                        title = o.optString("title", "SONA"),
                        artist = o.optString("artist", ""),
                        album = o.optString("album", ""),
                        cover = o.optString("cover", ""),
                        streamUrl = streamUrl,
                        startPositionMs = o.optLong("startPositionMs", 0L),
                        volume = o.optDouble("volume", 1.0).toFloat()
                    )
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun pauseNativeStream() {
            SonaBridgeBus.logAudioEvent("UI", "NativePause")
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.Pause)
        }

        @JavascriptInterface
        fun resumeNativeStream() {
            SonaBridgeBus.markInAppPlayIntent("native_resume")
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.Resume)
        }

        @JavascriptInterface
        fun stopNativeStream() {
            SonaBridgeBus.logAudioEvent("UI", "NativeStop")
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.Stop)
        }

        @JavascriptInterface
        fun seekNativeStream(positionMs: Long) {
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.Seek(positionMs))
        }

        @JavascriptInterface
        fun setNativeVolume(volume: Float) {
            SonaBridgeBus.sendNativeAudioCommand(NativeAudioCommand.Volume(volume))
        }

        @JavascriptInterface
        fun setNativeDsp(jsonStr: String) {
            try {
                val o = JSONObject(jsonStr)
                val eqArr = o.optJSONArray("eqDb")
                val eqDb = FloatArray(5) { idx ->
                    eqArr?.optDouble(idx, 0.0)?.toFloat() ?: 0f
                }
                SonaBridgeBus.sendNativeAudioCommand(
                    NativeAudioCommand.SetDsp(
                        eqEnabled = o.optBoolean("eqEnabled", true),
                        eqDb = eqDb,
                        reverbWet = o.optDouble("reverbWet", 0.0).toFloat().coerceIn(0f, 1f),
                        reverbSize = o.optDouble("reverbSize", 0.4).toFloat().coerceIn(0.1f, 1f),
                        reverbPreset = o.optString("reverbPreset", "off"),
                        speed = o.optDouble("speed", 1.0).toFloat().coerceIn(0.75f, 1.25f),
                        is8D = o.optBoolean("is8D", false)
                    )
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun setDriveMode(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    setImmersiveSystemBars(true)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    setImmersiveSystemBars(false)
                }
            }
        }

        @JavascriptInterface
        fun shareImageDataUrl(dataUrl: String, title: String, text: String) {
            val commaIdx = dataUrl.indexOf(',')
            if (commaIdx <= 0 || !dataUrl.startsWith("data:image/png;base64,")) return
            val b64 = dataUrl.substring(commaIdx + 1)
            if (b64.length > 10_000_000) return
            uiScope.launch {
                try {
                    val uri = withContext(Dispatchers.IO) {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        val dir = File(cacheDir, "shared_cards").apply { mkdirs() }
                        val outFile = File(dir, "sona_lyric_card.png")
                        outFile.writeBytes(bytes)
                        FileProvider.getUriForFile(
                            this@MainActivity,
                            "${BuildConfig.APPLICATION_ID}.fileprovider",
                            outFile
                        )
                    }
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        putExtra(Intent.EXTRA_SUBJECT, title.ifBlank { "SONA" })
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, title.ifBlank { "Compartir tarjeta SONA" }))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "No se pudo compartir la tarjeta", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun setKeepScreenOn(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun setSystemBarLight(light: Boolean) {
            runOnUiThread {
                try {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = light
                    controller.isAppearanceLightNavigationBars = light
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun checkForUpdate(manual: Boolean) {
            checkApkUpdate(manual)
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(downloadUrl: String) {
            uiScope.launch {
                AppUpdater.downloadAndInstall(
                    context = this@MainActivity,
                    downloadUrl = downloadUrl,
                    onProgress = { pct ->
                        webView.evaluateJavascript(
                            "window.SonaWebBridge && window.SonaWebBridge.onUpdateProgress($pct)",
                            null
                        )
                    },
                    onNeedsPermission = {
                        Toast.makeText(
                            this@MainActivity,
                            "Activa 'Permitir desde esta fuente' para SONA y vuelve a pulsar Actualizar",
                            Toast.LENGTH_LONG
                        ).show()
                        webView.evaluateJavascript(
                            "window.SonaWebBridge && window.SonaWebBridge.onUpdateError('Activa instalar apps desconocidas y pulsa Actualizar')",
                            null
                        )
                    },
                    onError = { msg ->
                        val msgJs = JSONObject.quote(msg)
                        webView.evaluateJavascript(
                            "window.SonaWebBridge && window.SonaWebBridge.onUpdateError($msgJs)",
                            null
                        )
                    }
                )
            }
        }
    }
}
