# Keep JavascriptInterface methods exposed to SONA WebView
-keepclassmembers class com.sona.music.MainActivity$SonaJsInterface {
    @android.webkit.JavascriptInterface <methods>;
}
