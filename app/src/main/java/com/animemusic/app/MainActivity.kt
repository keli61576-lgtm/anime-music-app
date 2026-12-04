package com.animemusic.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity(), PlaybackBridge.Listener {

    private lateinit var webView: WebView
    private lateinit var splashOverlay: View
    private lateinit var apiClient: ApiClient
    private lateinit var assetLoader: WebViewAssetLoader
    private val mainHandler = Handler(Looper.getMainLooper())
    private var splashHidden = false
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val cb = fileChooserCallback
        fileChooserCallback = null
        if (cb != null) {
            if (uri != null) {
                cb.onReceiveValue(arrayOf(uri))
            } else {
                cb.onReceiveValue(null)
            }
        }
    }

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        window.statusBarColor = Color.parseColor("#0C0C12")
        window.navigationBarColor = Color.parseColor("#0C0C12")

        webView = findViewById(R.id.webView)
        splashOverlay = findViewById(R.id.splashOverlay)
        apiClient = ApiClient.getInstance(applicationContext)

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        configureWebView()
        setupBackNavigation()
        PlaybackBridge.setListener(this)

        // Pre-warm session cleanly in background while WebView boots local UI
        lifecycleScope.launch(Dispatchers.IO) {
            apiClient.ensureSession(forceRenew = false)
        }

        // Safety fallback so splash never stalls indefinitely if offline on first launch
        mainHandler.postDelayed({ hideSplash() }, 9000L)

        val initialUrl = buildInitialAppUrl(intent)
        webView.loadUrl(initialUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val path = extractAppPath(intent)
        if (path != null) {
            val safePath = JSONObject.quote(path)
            webView.post {
                webView.evaluateJavascript(
                    "if(typeof window.__amdNavigateDeepLink==='function'){window.__amdNavigateDeepLink($safePath);}",
                    null
                )
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        PlaybackBridge.setListener(null)
        super.onDestroy()
    }

    private fun buildInitialAppUrl(intent: Intent?): String {
        val base = "https://appassets.androidplatform.net/assets/www/index.html"
        val deepPath = extractAppPath(intent)
        return if (!deepPath.isNullOrBlank()) {
            "$base?deep=${Uri.encode(deepPath)}"
        } else {
            base
        }
    }

    private fun extractAppPath(intent: Intent?): String? {
        val data = intent?.data ?: return null
        val p = data.path ?: return null
        return if (p.startsWith("/anime/") || p.startsWith("/u/") || p.startsWith("/p/")) p else null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#0C0C12"))
        webView.overScrollMode = View.OVER_SCROLL_NEVER

        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = false
        s.allowContentAccess = true
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false

        webView.addJavascriptInterface(WebAppBridge(), "AndroidApp")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val uri = request.url ?: return null
                val uriStr = uri.toString()

                // 1. Local bundled assets (index.html, native-bridge.js, etc.)
                if (uri.host == "appassets.androidplatform.net" && uri.path?.startsWith("/assets/") == true) {
                    return assetLoader.shouldInterceptRequest(uri)
                }

                // 2. Local disk-cached cover images & AniList posters
                if (request.method.equals("GET", ignoreCase = true) &&
                    (uriStr.contains("/api/cover") || uri.host?.endsWith("anilist.co") == true)
                ) {
                    val img = runBlocking(Dispatchers.IO) {
                        apiClient.fetchCoverOrImage(uriStr)
                    }
                    if (img != null) {
                        val mime = img.contentType.substringBefore(';').trim().ifEmpty { "image/jpeg" }
                        return WebResourceResponse(
                            mime,
                            null,
                            200,
                            "OK",
                            mapOf("Cache-Control" to "public, max-age=86400"),
                            ByteArrayInputStream(img.bytes)
                        )
                    }
                    return WebResourceResponse("image/png", null, 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                return null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val uri = request.url ?: return false
                val host = uri.host ?: ""
                if (host == "appassets.androidplatform.net") {
                    return false
                }
                if (uri.scheme == "http" || uri.scheme == "https") {
                    openExternal(uri.toString())
                    return true
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val mimeTypes = fileChooserParams?.acceptTypes
                    ?.filter { it.isNotBlank() }
                    ?.toTypedArray()
                    ?.takeIf { it.isNotEmpty() }
                    ?: arrayOf("image/*", "video/*")
                return try {
                    openDocumentLauncher.launch(mimeTypes)
                    true
                } catch (_: Exception) {
                    fileChooserCallback = null
                    false
                }
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){try{return typeof window.__amdHandleAndroidBack==='function'?window.__amdHandleAndroidBack():'exit';}catch(e){return 'exit';}})()"
                ) { raw ->
                    val cleaned = raw?.trim()?.trim('"') ?: "exit"
                    if (cleaned == "exit") {
                        moveTaskToBack(true)
                    }
                }
            }
        })
    }

    private fun hideSplash() {
        if (splashHidden) return
        splashHidden = true
        runOnUiThread {
            splashOverlay.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    splashOverlay.visibility = View.GONE
                }
                .start()
        }
    }

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
        }
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onSnapshot(snapshot: PlaybackBridge.PlaybackSnapshot) {
        val payload = JSONObject()
            .put("isPlaying", snapshot.isPlaying)
            .put("isLoading", snapshot.isLoading)
            .put("positionMs", snapshot.positionMs)
            .put("durationMs", snapshot.durationMs)
            .put("ended", snapshot.ended)
            .put("error", snapshot.error ?: "")
            .toString()

        webView.post {
            webView.evaluateJavascript(
                "if(typeof window.__amdNativePlayerState==='function'){window.__amdNativePlayerState($payload);}",
                null
            )
        }
    }

    override fun onRemoteAction(action: String) {
        val safe = JSONObject.quote(action)
        webView.post {
            webView.evaluateJavascript(
                "if(typeof window.__amdNativePlayerAction==='function'){window.__amdNativePlayerAction($safe);}",
                null
            )
        }
    }

    inner class WebAppBridge {

        @JavascriptInterface
        fun apiRequest(reqId: String, method: String, url: String, bodyJson: String?) {
            lifecycleScope.launch(Dispatchers.IO) {
                val res = apiClient.executeApiRequest(method, url, bodyJson)
                val b64 = Base64.encodeToString(res.body, Base64.NO_WRAP)
                val safeId = JSONObject.quote(reqId)
                val safeCt = JSONObject.quote(res.contentType)
                val safeB64 = JSONObject.quote(b64)
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript(
                        "if(window.__amdNativeResponse){window.__amdNativeResponse($safeId,${res.status},$safeCt,$safeB64);}",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun renewSession(reqId: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = apiClient.ensureSession(forceRenew = true)
                val safeId = JSONObject.quote(reqId)
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript(
                        "if(window.__amdNativeRenewCallback){window.__amdNativeRenewCallback($safeId,${if (ok) "true" else "false"});}",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun onAppReady() {
            hideSplash()
        }

        @JavascriptInterface
        fun playTrack(
            token: String,
            title: String,
            artist: String,
            coverUrl: String,
            fallbackCoverUrl: String,
        ) {
            mainHandler.post {
                ensureNotificationPermissionIfNeeded()
                PlaybackBridge.playTrack(
                    applicationContext,
                    token,
                    title,
                    artist,
                    coverUrl,
                    fallbackCoverUrl
                )
            }
        }

        @JavascriptInterface
        fun updateTrackMetadata(title: String, artist: String, coverUrl: String) {
            mainHandler.post {
                PlaybackBridge.updateMetadata(title, artist, coverUrl)
            }
        }

        @JavascriptInterface
        fun togglePlayPause() {
            mainHandler.post { PlaybackBridge.togglePlayPause() }
        }

        @JavascriptInterface
        fun seekTo(positionMs: Long) {
            mainHandler.post { PlaybackBridge.seekTo(positionMs) }
        }

        @JavascriptInterface
        fun setVolume(volume: Float) {
            mainHandler.post { PlaybackBridge.setVolume(volume) }
        }

        @JavascriptInterface
        fun stopPlayback() {
            mainHandler.post { PlaybackBridge.stopPlayback() }
        }

        @JavascriptInterface
        fun downloadTrack(reqId: String, token: String, fileName: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val safeId = JSONObject.quote(reqId)
                val res = apiClient.downloadTrackToMusic(token, fileName) { pct ->
                    webView.post {
                        webView.evaluateJavascript(
                            "if(window.__amdNativeDownloadProgress){window.__amdNativeDownloadProgress($safeId,$pct,false,'');}",
                            null
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    if (res.isSuccess) {
                        webView.evaluateJavascript(
                            "if(window.__amdNativeDownloadProgress){window.__amdNativeDownloadProgress($safeId,100,true,'');}",
                            null
                        )
                    } else {
                        val errMsg = JSONObject.quote(res.exceptionOrNull()?.message ?: "Download error")
                        webView.evaluateJavascript(
                            "if(window.__amdNativeDownloadProgress){window.__amdNativeDownloadProgress($safeId,0,true,$errMsg);}",
                            null
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            val mapped = text.replace(
                "https://appassets.androidplatform.net",
                BuildConfig.API_BASE_URL
            )
            mainHandler.post {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Anime Music™", mapped))
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            mainHandler.post { openExternal(url) }
        }

        @JavascriptInterface
        fun clearLocalCache() {
            lifecycleScope.launch(Dispatchers.IO) {
                apiClient.clearAllCaches()
            }
        }
    }
}
