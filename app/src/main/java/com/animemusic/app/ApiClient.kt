package com.animemusic.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ApiClient private constructor(context: Context) {

    data class ApiResult(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
    )

    private val appContext = context.applicationContext
    val cookieJar = PersistentCookieJar(appContext)
    val cacheDb = AppCacheDb(appContext)
    val imageCache = DiskImageCache(appContext)
    private val sessionMutex = Mutex()
    private var lastKnownSid: String? = cookieJar.getCookieValue("amd_sid")

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    companion object {
        @Volatile
        private var instance: ApiClient? = null

        fun getInstance(context: Context): ApiClient {
            return instance ?: synchronized(this) {
                instance ?: ApiClient(context).also { instance = it }
            }
        }
    }

    fun resolveApiUrl(rawUrl: String): String {
        return when {
            rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
            rawUrl.startsWith("/") -> "${BuildConfig.API_BASE_URL}$rawUrl"
            else -> "${BuildConfig.API_BASE_URL}/$rawUrl"
        }
    }

    fun buildStreamUrl(token: String): String {
        val enc = URLEncoder.encode(token, "UTF-8")
        return "${BuildConfig.API_BASE_URL}/api/play?id=$enc"
    }

    suspend fun ensureSession(forceRenew: Boolean = false): Boolean {
        return sessionMutex.withLock {
            if (!forceRenew && cookieJar.hasValidCookie("amd_sid")) {
                return@withLock true
            }
            if (forceRenew) {
                cookieJar.clearSessionCookie()
            }
            val reqBuilder = Request.Builder()
                .url("${BuildConfig.API_BASE_URL}/api/app/session")
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .header("X-AMD-App", "android-v1")
                .header("Accept", "application/json")
            if (BuildConfig.APP_CLIENT_KEY.isNotBlank()) {
                reqBuilder.header("X-App-Key", BuildConfig.APP_CLIENT_KEY)
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val ok = resp.isSuccessful
                    val newSid = cookieJar.getCookieValue("amd_sid")
                    if (newSid != null && newSid != lastKnownSid) {
                        cacheDb.clearScope("session")
                        lastKnownSid = newSid
                    }
                    ok
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun executeApiRequest(
        method: String,
        rawUrl: String,
        bodyJson: String?,
    ): ApiResult {
        val targetUrl = resolveApiUrl(rawUrl)
        val upperMethod = method.uppercase()
        val parsedUri = Uri.parse(targetUrl)
        val path = parsedUri.path ?: ""
        val isOwnApi = targetUrl.startsWith(BuildConfig.API_BASE_URL)
        val isAniList = parsedUri.host == "graphql.anilist.co"

        val cacheSpec = resolveCacheSpec(upperMethod, path, targetUrl, bodyJson, isAniList)

        if (cacheSpec != null) {
            if (cacheSpec.scope == "session" && !cookieJar.hasValidCookie("amd_sid")) {
                ensureSession(forceRenew = false)
            }
            val currentSid = cookieJar.getCookieValue("amd_sid") ?: ""
            val fullCacheKey = if (cacheSpec.scope == "session") {
                "${cacheSpec.key}|sid:$currentSid"
            } else {
                cacheSpec.key
            }
            val hit = cacheDb.get(fullCacheKey, allowExpired = false)
            if (hit != null) {
                return ApiResult(hit.status, hit.contentType, hit.body)
            }
        }

        if (isOwnApi && needsSessionBootstrap(path) && !cookieJar.hasValidCookie("amd_sid")) {
            ensureSession(forceRenew = false)
        }

        if (isOwnApi && isMutationPath(path)) {
            invalidateRelatedCaches(path)
        }

        var result = performHttpCall(upperMethod, targetUrl, bodyJson, isOwnApi)

        if (isOwnApi && result.status == 401 && isSessionRequiredBody(result.body)) {
            if (ensureSession(forceRenew = true)) {
                result = performHttpCall(upperMethod, targetUrl, bodyJson, isOwnApi)
            }
        }

        if (cacheSpec != null && result.status in 200..299 && result.body.isNotEmpty()) {
            val currentSid = cookieJar.getCookieValue("amd_sid") ?: ""
            val fullCacheKey = if (cacheSpec.scope == "session") {
                "${cacheSpec.key}|sid:$currentSid"
            } else {
                cacheSpec.key
            }
            cacheDb.put(
                key = fullCacheKey,
                scope = cacheSpec.scope,
                status = result.status,
                contentType = result.contentType,
                body = result.body,
                ttlMs = cacheSpec.ttlMs,
            )
            return result
        }

        // Offline fallback: serve stale cached entry if network fails cleanly
        if (result.status == 503 && cacheSpec != null) {
            val currentSid = cookieJar.getCookieValue("amd_sid") ?: ""
            val fullCacheKey = if (cacheSpec.scope == "session") {
                "${cacheSpec.key}|sid:$currentSid"
            } else {
                cacheSpec.key
            }
            val stale = cacheDb.get(fullCacheKey, allowExpired = true)
            if (stale != null) {
                return ApiResult(stale.status, stale.contentType, stale.body)
            }
        }

        return result
    }

    private fun performHttpCall(
        method: String,
        targetUrl: String,
        bodyJson: String?,
        isOwnApi: Boolean,
    ): ApiResult {
        val builder = Request.Builder().url(targetUrl)
        if (isOwnApi) {
            builder.header("X-AMD-App", "android-v1")
        }

        when (method) {
            "GET", "HEAD" -> builder.method(method, null)
            else -> {
                val payload = (bodyJson ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
                builder.method(method, payload)
                builder.header("Content-Type", "application/json")
            }
        }

        return try {
            httpClient.newCall(builder.build()).execute().use { resp ->
                val ct = resp.header("Content-Type") ?: "application/json; charset=utf-8"
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                ApiResult(resp.code, ct, bytes)
            }
        } catch (e: Exception) {
            val errJson = JSONObject().put("error", e.message ?: "Network error").toString()
            ApiResult(503, "application/json; charset=utf-8", errJson.toByteArray(Charsets.UTF_8))
        }
    }

    suspend fun fetchCoverOrImage(rawUrl: String): DiskImageCache.CachedImage? {
        val isOwnCover = rawUrl.contains("/api/cover")
        val targetUrl = if (isOwnCover) {
            val q = Uri.parse(rawUrl).encodedQuery
            if (q != null) "${BuildConfig.API_BASE_URL}/api/cover?$q" else "${BuildConfig.API_BASE_URL}/api/cover"
        } else {
            rawUrl
        }
        val cacheKey = if (isOwnCover) {
            // /api/cover?id=<token> changes token per session; keep separate short key, AniList CDN keys forever
            "cover:${Uri.parse(rawUrl).getQueryParameter("id") ?: rawUrl}"
        } else {
            "img:$targetUrl"
        }

        imageCache.get(cacheKey)?.let { return it }

        if (isOwnCover && !cookieJar.hasValidCookie("amd_sid")) {
            ensureSession(forceRenew = false)
        }

        val req = Request.Builder()
            .url(targetUrl)
            .get()
            .apply {
                if (isOwnCover) header("X-AMD-App", "android-v1")
            }
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.isEmpty()) return null
                val ct = resp.header("Content-Type") ?: "image/jpeg"
                imageCache.put(cacheKey, bytes, ct)
                DiskImageCache.CachedImage(bytes, ct)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadTrackToMusic(
        token: String,
        fileName: String,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        ensureSession(forceRenew = false)
        val safeName = sanitizeFileName(fileName)
        val payload = JSONObject().put("id", token).toString()

        var resp = executeDownloadRequest(payload)
        if (resp.code == 401) {
            resp.close()
            if (ensureSession(forceRenew = true)) {
                resp = executeDownloadRequest(payload)
            }
        }

        resp.use { r ->
            if (!r.isSuccessful) {
                return Result.failure(IllegalStateException("HTTP ${r.code}"))
            }
            val body = r.body ?: return Result.failure(IllegalStateException("Empty body"))
            val total = body.contentLength()
            val mime = guessAudioMime(safeName)

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToMediaStoreQ(safeName, mime, total, body.byteStream(), onProgress)
            } else {
                saveToLegacyMusicDir(safeName, mime, total, body.byteStream(), onProgress)
            }
        }
    }

    private fun executeDownloadRequest(payloadJson: String) = httpClient.newCall(
        Request.Builder()
            .url("${BuildConfig.API_BASE_URL}/api/download")
            .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            .header("Content-Type", "application/json")
            .header("X-AMD-App", "android-v1")
            .build()
    ).execute()

    private fun saveToMediaStoreQ(
        fileName: String,
        mime: String,
        totalBytes: Long,
        input: java.io.InputStream,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        val resolver = appContext.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Anime Music")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)
            ?: return Result.failure(IllegalStateException("MediaStore insert failed"))

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                copyWithProgress(input, out, totalBytes, onProgress)
            } ?: throw IllegalStateException("Unable to open output stream")

            val doneCv = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneCv, null, null)
            onProgress(100)
            Result.success(fileName)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            Result.failure(e)
        }
    }

    private fun saveToLegacyMusicDir(
        fileName: String,
        mime: String,
        totalBytes: Long,
        input: java.io.InputStream,
        onProgress: (Int) -> Unit,
    ): Result<String> {
        val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val targetDir = File(baseDir, "Anime Music").apply { mkdirs() }
        val outFile = File(targetDir, fileName)
        return try {
            FileOutputStream(outFile).use { out ->
                copyWithProgress(input, out, totalBytes, onProgress)
            }
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(outFile.absolutePath),
                arrayOf(mime),
                null
            )
            onProgress(100)
            Result.success(fileName)
        } catch (e: Exception) {
            outFile.delete()
            Result.failure(e)
        }
    }

    private fun copyWithProgress(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        totalBytes: Long,
        onProgress: (Int) -> Unit,
    ) {
        val buf = ByteArray(16 * 1024)
        var readTotal = 0L
        var lastPct = -1
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            readTotal += n
            if (totalBytes > 0) {
                val pct = ((readTotal * 100L) / totalBytes).toInt().coerceIn(0, 99)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(pct)
                }
            }
        }
        out.flush()
    }

    fun clearAllCaches() {
        cacheDb.clearAll()
        imageCache.clear()
    }

    private data class CacheSpec(val key: String, val scope: String, val ttlMs: Long)

    private fun resolveCacheSpec(
        method: String,
        path: String,
        fullUrl: String,
        bodyJson: String?,
        isAniList: Boolean,
    ): CacheSpec? {
        if (isAniList && method == "POST") {
            return CacheSpec("anilist:${bodyJson ?: ""}", "global", 7L * 24L * 3600L * 1000L)
        }
        if (method == "GET") {
            return when (path) {
                "/api/app/config" -> CacheSpec("GET:$path", "global", 24L * 3600L * 1000L)
                "/api/public-playlists" -> CacheSpec("GET:$fullUrl", "global", 2L * 60L * 1000L)
                "/api/public-playlist" -> CacheSpec("GET:$fullUrl", "global", 2L * 60L * 1000L)
                "/api/users" -> CacheSpec("GET:$fullUrl", "global", 2L * 60L * 1000L)
                "/api/profile" -> CacheSpec("GET:$fullUrl", "global", 2L * 60L * 1000L)
                "/api/stats" -> CacheSpec("GET:$fullUrl", "global", 60L * 1000L)
                else -> null
            }
        }
        if (method == "POST") {
            return when (path) {
                "/api/list" -> CacheSpec("POST:/api/list:${bodyJson ?: "{}"}", "session", 30L * 60L * 1000L)
                "/api/meta" -> CacheSpec("POST:/api/meta:${bodyJson ?: "{}"}", "session", 24L * 3600L * 1000L)
                else -> null
            }
        }
        return null
    }

    private fun needsSessionBootstrap(path: String): Boolean {
        return path == "/api/list" ||
            path == "/api/meta" ||
            path == "/api/meta-sync" ||
            path == "/api/play" ||
            path == "/api/download"
    }

    private fun isMutationPath(path: String): Boolean {
        return path.startsWith("/api/public-playlist") ||
            path.startsWith("/api/account") ||
            path.startsWith("/api/follow") ||
            path.startsWith("/api/stats/play") ||
            path.startsWith("/api/auth/")
    }

    private fun invalidateRelatedCaches(path: String) {
        when {
            path.startsWith("/api/public-playlist") -> {
                cacheDb.invalidateByPrefix("GET:${BuildConfig.API_BASE_URL}/api/public-playlist")
            }
            path.startsWith("/api/account") || path.startsWith("/api/follow") -> {
                cacheDb.invalidateByPrefix("GET:${BuildConfig.API_BASE_URL}/api/profile")
                cacheDb.invalidateByPrefix("GET:${BuildConfig.API_BASE_URL}/api/users")
            }
            path.startsWith("/api/stats/play") -> {
                cacheDb.invalidateByPrefix("GET:${BuildConfig.API_BASE_URL}/api/stats")
            }
        }
    }

    private fun isSessionRequiredBody(body: ByteArray): Boolean {
        if (body.isEmpty() || body.size > 2048) return false
        val txt = String(body, Charsets.UTF_8)
        return txt.contains("session_required")
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifEmpty { "anime_music_track.mp3" }
    }

    private fun guessAudioMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            else -> "audio/mpeg"
        }
    }
}
