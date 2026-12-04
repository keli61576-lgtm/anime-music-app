package com.animemusic.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

object PlaybackBridge {
    data class PlaybackSnapshot(
        val isPlaying: Boolean,
        val isLoading: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val ended: Boolean = false,
        val error: String? = null,
    )

    interface Listener {
        fun onSnapshot(snapshot: PlaybackSnapshot)
        fun onRemoteAction(action: String)
    }

    private var listenerRef: WeakReference<Listener>? = null
    internal var serviceRef: WeakReference<MediaPlaybackService>? = null
    internal var lastSnapshot = PlaybackSnapshot(false, false, 0L, 0L)
    internal var pendingTrack: PendingTrack? = null
    internal var volume: Float = 1.0f

    internal data class PendingTrack(
        val token: String,
        val title: String,
        val artist: String,
        val coverUrl: String,
        val fallbackCoverUrl: String,
    )

    fun setListener(listener: Listener?) {
        listenerRef = if (listener != null) WeakReference(listener) else null
        if (listener != null) {
            listener.onSnapshot(lastSnapshot)
        }
    }

    internal fun dispatchSnapshot(s: PlaybackSnapshot) {
        lastSnapshot = s
        listenerRef?.get()?.onSnapshot(s)
    }

    internal fun emitRemoteAction(action: String) {
        listenerRef?.get()?.onRemoteAction(action)
    }

    fun playTrack(
        context: Context,
        token: String,
        title: String,
        artist: String,
        coverUrl: String,
        fallbackCoverUrl: String,
    ) {
        val track = PendingTrack(token, title, artist, coverUrl, fallbackCoverUrl)
        pendingTrack = track
        val svc = serviceRef?.get()
        if (svc != null) {
            svc.playTrackInternal(track)
        } else {
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_PLAY_PENDING
            }
            context.startService(intent)
        }
    }

    fun updateMetadata(title: String, artist: String, coverUrl: String) {
        pendingTrack = pendingTrack?.copy(title = title, artist = artist, coverUrl = coverUrl)
        serviceRef?.get()?.updateActiveMetadata(title, artist)
    }

    fun togglePlayPause() {
        serviceRef?.get()?.togglePlayPauseInternal()
    }

    fun seekTo(ms: Long) {
        serviceRef?.get()?.seekToInternal(ms)
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        serviceRef?.get()?.setVolumeInternal(volume)
    }

    fun stopPlayback() {
        pendingTrack = null
        serviceRef?.get()?.stopPlaybackInternal()
    }
}

@OptIn(UnstableApi::class)
class MediaPlaybackService : MediaSessionService() {

    companion object {
        const val ACTION_PLAY_PENDING = "com.animemusic.app.PLAY_PENDING"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var apiClient: ApiClient
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var forwardingPlayer: ForwardingPlayer
    private var mediaSession: MediaSession? = null
    private var playPrepareJob: Job? = null
    private var activeToken: String = ""

    private val ticker = object : Runnable {
        override fun run() {
            pushState(ended = false, error = null)
            if (::exoPlayer.isInitialized &&
                (exoPlayer.isPlaying || exoPlayer.playbackState == Player.STATE_BUFFERING)
            ) {
                mainHandler.postDelayed(this, 450L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        apiClient = ApiClient.getInstance(applicationContext)
        PlaybackBridge.serviceRef = WeakReference(this)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(apiClient.httpClient)

        exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                volume = PlaybackBridge.volume
            }

        forwardingPlayer = object : ForwardingPlayer(exoPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .addAll(
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                    )
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun seekToNext() {
                PlaybackBridge.emitRemoteAction("next")
            }

            override fun seekToNextMediaItem() {
                PlaybackBridge.emitRemoteAction("next")
            }

            override fun seekToPrevious() {
                if (wrappedPlayer.currentPosition > 3500L) {
                    wrappedPlayer.seekTo(0L)
                } else {
                    PlaybackBridge.emitRemoteAction("prev")
                }
            }

            override fun seekToPreviousMediaItem() {
                seekToPrevious()
            }
        }

        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                pushState(ended = false, error = null)
                mainHandler.removeCallbacks(ticker)
                if (isPlaying || exoPlayer.playbackState == Player.STATE_BUFFERING) {
                    mainHandler.post(ticker)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    mainHandler.removeCallbacks(ticker)
                    pushState(ended = true, error = null)
                    PlaybackBridge.emitRemoteAction("ended")
                } else {
                    pushState(ended = false, error = null)
                    if (playbackState == Player.STATE_BUFFERING || exoPlayer.isPlaying) {
                        mainHandler.removeCallbacks(ticker)
                        mainHandler.post(ticker)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                mainHandler.removeCallbacks(ticker)
                pushState(ended = false, error = error.localizedMessage ?: "Play error")
            }
        })

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(sessionPendingIntent)
            .build()

        PlaybackBridge.pendingTrack?.let {
            playTrackInternal(it)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PLAY_PENDING) {
            PlaybackBridge.pendingTrack?.let { playTrackInternal(it) }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!::exoPlayer.isInitialized || !exoPlayer.playWhenReady) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(ticker)
        playPrepareJob?.cancel()
        if (PlaybackBridge.serviceRef?.get() === this) {
            PlaybackBridge.serviceRef = null
        }
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    internal fun playTrackInternal(track: PlaybackBridge.PendingTrack) {
        activeToken = track.token
        playPrepareJob?.cancel()
        PlaybackBridge.dispatchSnapshot(
            PlaybackBridge.PlaybackSnapshot(
                isPlaying = false,
                isLoading = true,
                positionMs = 0L,
                durationMs = 0L,
            )
        )

        playPrepareJob = scope.launch {
            withContext(Dispatchers.IO) {
                apiClient.ensureSession(forceRenew = false)
            }
            if (activeToken != track.token) return@launch

            val streamUrl = apiClient.buildStreamUrl(track.token)
            val artBytes = withContext(Dispatchers.IO) {
                val primary = if (track.coverUrl.isNotBlank()) {
                    apiClient.fetchCoverOrImage(track.coverUrl)
                } else null
                if (primary != null) primary
                else if (track.fallbackCoverUrl.isNotBlank()) {
                    apiClient.fetchCoverOrImage(track.fallbackCoverUrl)
                } else null
            }

            if (activeToken != track.token) return@launch

            val metaBuilder = MediaMetadata.Builder()
                .setTitle(track.title.ifBlank { "Anime Music™" })
                .setArtist(track.artist.ifBlank { "Anime Music™" })
            if (artBytes != null && artBytes.bytes.isNotEmpty()) {
                metaBuilder.setArtworkData(artBytes.bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            } else if (track.fallbackCoverUrl.isNotBlank()) {
                metaBuilder.setArtworkUri(Uri.parse(track.fallbackCoverUrl))
            }

            val item = MediaItem.Builder()
                .setUri(streamUrl)
                .setMediaMetadata(metaBuilder.build())
                .build()

            exoPlayer.setMediaItem(item)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            exoPlayer.play()
        }
    }

    internal fun updateActiveMetadata(title: String, artist: String) {
        if (!::exoPlayer.isInitialized || exoPlayer.mediaItemCount == 0) return
        val current = exoPlayer.currentMediaItem ?: return
        val existingMeta = current.mediaMetadata
        val nextMeta = existingMeta.buildUpon()
            .setTitle(title.ifBlank { existingMeta.title ?: "Anime Music™" })
            .setArtist(artist.ifBlank { existingMeta.artist ?: "Anime Music™" })
            .build()
        val updated = current.buildUpon().setMediaMetadata(nextMeta).build()
        val pos = exoPlayer.currentPosition
        val wasPlaying = exoPlayer.playWhenReady
        exoPlayer.replaceMediaItem(0, updated, pos)
        exoPlayer.playWhenReady = wasPlaying
    }

    internal fun togglePlayPauseInternal() {
        if (!::exoPlayer.isInitialized) return
        if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else {
            exoPlayer.play()
        }
    }

    internal fun seekToInternal(ms: Long) {
        if (!::exoPlayer.isInitialized) return
        exoPlayer.seekTo(ms.coerceAtLeast(0L))
        pushState(ended = false, error = null)
    }

    internal fun setVolumeInternal(vol: Float) {
        if (::exoPlayer.isInitialized) {
            exoPlayer.volume = vol.coerceIn(0f, 1f)
        }
    }

    internal fun stopPlaybackInternal() {
        playPrepareJob?.cancel()
        activeToken = ""
        mainHandler.removeCallbacks(ticker)
        if (::exoPlayer.isInitialized) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        PlaybackBridge.dispatchSnapshot(
            PlaybackBridge.PlaybackSnapshot(false, false, 0L, 0L)
        )
    }

    private fun pushState(ended: Boolean, error: String?) {
        if (!::exoPlayer.isInitialized) return
        val dur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val buffering = exoPlayer.playbackState == Player.STATE_BUFFERING
        PlaybackBridge.dispatchSnapshot(
            PlaybackBridge.PlaybackSnapshot(
                isPlaying = exoPlayer.isPlaying,
                isLoading = buffering,
                positionMs = pos,
                durationMs = dur,
                ended = ended,
                error = error,
            )
        )
    }
}
