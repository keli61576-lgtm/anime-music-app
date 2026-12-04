# ProGuard rules for Anime Music™
-keepattributes *Annotation*
-keepclassmembers class com.animemusic.app.MainActivity$WebAppBridge {
    @android.webkit.JavascriptInterface <methods>;
}
