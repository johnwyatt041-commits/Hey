package com.kooo.hey.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.kooo.hey.MusicPlaybackService
import com.kooo.hey.config.AppConfig
import com.kooo.hey.log.AppLog
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages music playback from local files.
 * Scans a configurable folder (default: Download/music) for audio files.
 */
class MusicPlayerManager(private val context: Context) {

    private val ctx = context.applicationContext

    companion object {
        private const val TAG = "MusicPlayerManager"
        private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "flac", "ogg", "m4a", "aac", "wma")
        private const val AMP_COLD_WARMUP_MS = 250L
        private const val EXTERNAL_BUS_WARMUP_MS = 180L
        private const val EXTERNAL_IDLE_THRESHOLD_MS = 5_000L
        private const val FALLBACK_WAKELOCK_TIMEOUT_MS = 60_000L
    }

    enum class PlayMode { SINGLE, LIST_LOOP, SINGLE_LOOP }

    data class Track(val name: String, val path: String)

    private val appConfig = AppConfig(context)
    private val audioManager by lazy { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val stateLock = Any()
    private val focusLock = Any()
    private val wakeLockLock = Any()
    private val playbackGeneration = AtomicLong(0L)

    // Single on-demand worker thread; automatically terminates after 15s idle (zero resident cost).
    private val playbackExecutor = ThreadPoolExecutor(
        1, 1, 15L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply { allowCoreThreadTimeOut(true) }

    @Volatile private var mediaPlayer: MediaPlayer? = null
    @Volatile private var softPlayer: SoftwareAudioPlayer? = null
    @Volatile private var usingSoftPlayer = false
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var lastPlayStartTime: Long = 0L
    @Volatile private var lastPlayRequestTime: Long = 0L
    @Volatile private var lastExternalAudioEndTime: Long = 0L

    private var playbackFocusRequest: AudioFocusRequest? = null
    private var playbackFocusUsage: Int = -1
    private var playbackFocusGain: Int = -1
    private var fallbackWakeLock: PowerManager.WakeLock? = null

    var playMode: PlayMode
        get() = PlayMode.entries.getOrElse(appConfig.musicPlayMode) { PlayMode.LIST_LOOP }
        set(value) { appConfig.musicPlayMode = value.ordinal }

    var playlist: List<Track> = emptyList()
        private set
    var currentIndex: Int = -1
        private set
    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var isPreparing: Boolean = false
        private set

    /** True if currently playing a one-shot track (e.g. quick sound) that must not auto-advance or loop. */
    @Volatile var isOneShotPlayback: Boolean = false
        private set

    /** Custom independent volume for currently playing one-shot track, if any. */
    @Volatile var currentCustomVolume: Float? = null
        private set

    @Volatile var currentTrack: Track? = null
        private set

    val elapsedSincePlayRequestMs: Long
        get() {
            val t = lastPlayRequestTime
            return if (t <= 0L) Long.MAX_VALUE else (System.currentTimeMillis() - t).coerceAtLeast(0L)
        }

    fun isTrackActive(path: String): Boolean =
        path.isNotEmpty() && (isPlaying || isPreparing) && currentTrack?.path == path

    /** Called when track starts or changes */
    var onTrackChanged: ((Track, Int) -> Unit)? = null

    /** Called periodically with (currentMs, totalMs) */
    var onProgress: ((Int, Int) -> Unit)? = null

    /** Called when playback completes */
    var onComplete: (() -> Unit)? = null

    /** Called when playback state changes */
    var onPlayStateChanged: ((Boolean) -> Unit)? = null

    private val playStateListeners = mutableListOf<(Boolean) -> Unit>()
    private val trackChangedListeners = mutableListOf<(Track, Int) -> Unit>()

    fun addPlayStateListener(listener: (Boolean) -> Unit) {
        if (!playStateListeners.contains(listener)) playStateListeners.add(listener)
    }

    fun removePlayStateListener(listener: (Boolean) -> Unit) {
        playStateListeners.remove(listener)
    }

    fun addTrackChangedListener(listener: (Track, Int) -> Unit) {
        if (!trackChangedListeners.contains(listener)) trackChangedListeners.add(listener)
    }

    fun removeTrackChangedListener(listener: (Track, Int) -> Unit) {
        trackChangedListeners.remove(listener)
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            handler.post(action)
        }
    }

    private fun notifyPlayState(playing: Boolean) {
        runOnMain {
            onPlayStateChanged?.invoke(playing)
            playStateListeners.forEach { it.invoke(playing) }
        }
    }

    private fun notifyTrackChanged(track: Track, index: Int) {
        runOnMain {
            onTrackChanged?.invoke(track, index)
            trackChangedListeners.forEach { it.invoke(track, index) }
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            try {
                val mp = mediaPlayer
                if (mp != null && mp.isPlaying) {
                    onProgress?.invoke(mp.currentPosition, mp.duration)
                }
            } catch (_: Exception) { }
            if (isPlaying) handler.postDelayed(this, 500)
        }
    }

    /**
     * Scan the configured music folder for audio files.
     */
    fun scanMusicFolder(): List<Track> {
        val folderPath = appConfig.musicFolderPath
        val folder = File(folderPath)
        AppLog.d(TAG, "Scanning music folder: $folderPath")

        if (!folder.exists() || !folder.isDirectory) {
            AppLog.w(TAG, "Music folder not found: $folderPath")
            playlist = emptyList()
            return playlist
        }

        val tracks = folder.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in AUDIO_EXTENSIONS }
            ?.sortedBy { it.name.lowercase() }
            ?.map { Track(it.nameWithoutExtension, it.absolutePath) }
            ?: emptyList()

        playlist = tracks
        AppLog.d(TAG, "Found ${tracks.size} tracks")
        return tracks
    }

    /**
     * Play a track by index in the playlist.
     */
    fun play(index: Int) {
        if (index < 0 || index >= playlist.size) return
        isOneShotPlayback = false
        currentIndex = index
        val track = playlist[index]
        playTrackInternal(track, isOneShot = false)
    }

    /**
     * Play a track directly by file path (e.g. quick sound).
     * Defaults to one-shot playback so it stops when finished and never loops/auto-advances.
     */
    fun playPath(
        path: String,
        title: String? = null,
        isOneShot: Boolean = true,
        volume: Float? = null,
        onStarted: ((Boolean) -> Unit)? = null
    ) {
        val file = File(path)
        if (!file.exists()) {
            AppLog.w(TAG, "File not found: $path")
            onStarted?.invoke(false)
            return
        }
        val track = Track(title ?: file.nameWithoutExtension, file.absolutePath)
        isOneShotPlayback = isOneShot
        if (!isOneShot) {
            currentIndex = playlist.indexOfFirst { it.path == file.absolutePath }
        }
        playTrackInternal(track, volume, isOneShot, onStarted)
    }

    private fun isMusicExternal(): Boolean =
        appConfig.musicSpeakerDestination == AppConfig.MUSIC_SPEAKER_EXTERNAL

    private fun getMusicEffectiveUsage(): Int {
        val outDevice = if (isMusicExternal()) findOutputDeviceById(appConfig.outputDeviceId) else null
        if (outDevice != null) return 0
        return if (isMusicExternal()) {
            appConfig.audioUsage
        } else {
            AudioAttributes.USAGE_MEDIA
        }
    }

    private fun playTrackInternal(
        track: Track,
        volume: Float? = null,
        isOneShot: Boolean = isOneShotPlayback,
        onStarted: ((Boolean) -> Unit)? = null
    ) {
        val gen = playbackGeneration.incrementAndGet()
        val oldSoft: SoftwareAudioPlayer?
        val oldMp: MediaPlayer?
        synchronized(stateLock) {
            oldSoft = softPlayer
            softPlayer = null
            oldMp = mediaPlayer
            mediaPlayer = null
            usingSoftPlayer = false
            currentTrack = track
            currentCustomVolume = volume
            isPlaying = false
            isPreparing = true
            lastPlayRequestTime = System.currentTimeMillis()
        }
        runOnMain { handler.removeCallbacks(progressRunnable) }

        playbackExecutor.execute {
            releasePlayers(oldSoft, oldMp)
            if (playbackGeneration.get() != gen) {
                cleanupIfOrphaned()
                onStarted?.invoke(false)
                return@execute
            }

            val isExternal = isMusicExternal()
            val outDevice = if (isExternal) findOutputDeviceById(appConfig.outputDeviceId) else null
            val effectiveUsage = getMusicEffectiveUsage()
            val focusUsage = if (isExternal) appConfig.audioUsage else AudioAttributes.USAGE_MEDIA
            val vol = (volume ?: appConfig.musicVolume).coerceIn(0f, 1f)

            val focusJustAcquired = requestPlaybackAudioFocus(focusUsage, isOneShot)
            val ampColdStarted = AmpManager.acquire(ctx, "music")
            val wakeStartMs = System.currentTimeMillis()

            var mp: MediaPlayer? = null
            try {
                mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(effectiveUsage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
                    if (outDevice != null) {
                        setPreferredDevice(outDevice)
                        AppLog.d(TAG, "Music output device: id=${outDevice.id} addr=${outDevice.address}")
                    }
                    setOnErrorListener { _, what, extra ->
                        AppLog.e(TAG, "MediaPlayer error: what=$what extra=$extra, falling back to software decoder")
                        if (playbackGeneration.get() == gen) {
                            playbackExecutor.execute { fallbackToSoftPlayer(track, volume, gen, isOneShot, null) }
                        }
                        true
                    }
                    setDataSource(track.path)
                    prepare()
                    setVolume(vol, vol)
                    setOnCompletionListener {
                        handler.post { handleTrackCompletion(gen) }
                    }
                }

                val requiredWarmupMs = when {
                    ampColdStarted -> AMP_COLD_WARMUP_MS
                    isExternal && focusJustAcquired &&
                        (System.currentTimeMillis() - lastExternalAudioEndTime > EXTERNAL_IDLE_THRESHOLD_MS) ->
                        EXTERNAL_BUS_WARMUP_MS
                    else -> 0L
                }
                if (requiredWarmupMs > 0L) {
                    AppLog.d(
                        TAG,
                        "Audio warmup wait: required=${requiredWarmupMs}ms (ampCold=$ampColdStarted, focusNew=$focusJustAcquired)"
                    )
                    if (!waitWarmupInterruptibly(wakeStartMs, requiredWarmupMs, gen)) {
                        releaseMediaPlayerQuietly(mp)
                        cleanupIfOrphaned()
                        onStarted?.invoke(false)
                        return@execute
                    }
                }

                var committed = false
                synchronized(stateLock) {
                    if (playbackGeneration.get() == gen) {
                        mediaPlayer = mp
                        isPreparing = false
                        isPlaying = true
                        lastPlayStartTime = System.currentTimeMillis()
                        mp.start()
                        committed = true
                    }
                }
                if (!committed) {
                    releaseMediaPlayerQuietly(mp)
                    cleanupIfOrphaned()
                    onStarted?.invoke(false)
                    return@execute
                }

                val fgsStarted = startPlaybackService(track.name)
                if (!fgsStarted) {
                    acquireFallbackWakeLock()
                } else {
                    releaseFallbackWakeLock()
                }
                notifyTrackChanged(track, currentIndex)
                notifyPlayState(true)
                runOnMain { handler.post(progressRunnable) }
                AppLog.d(TAG, "Playing: ${track.name} (usage=$effectiveUsage, vol=$vol, customVolume=${volume != null}, fgs=$fgsStarted)")
                onStarted?.invoke(true)
            } catch (e: Exception) {
                AppLog.w(TAG, "MediaPlayer failed for: ${track.name}, trying software decoder", e)
                releaseMediaPlayerQuietly(mp)
                fallbackToSoftPlayer(track, volume, gen, isOneShot, onStarted)
            }
        }
    }

    private fun waitWarmupInterruptibly(wakeStartMs: Long, requiredWarmupMs: Long, gen: Long): Boolean {
        while (playbackGeneration.get() == gen) {
            val remaining = requiredWarmupMs - (System.currentTimeMillis() - wakeStartMs)
            if (remaining <= 0L) return true
            try {
                Thread.sleep(minOf(remaining, 25L))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    private fun fallbackToSoftPlayer(
        track: Track,
        volume: Float? = null,
        gen: Long = playbackGeneration.get(),
        isOneShot: Boolean = isOneShotPlayback,
        onStarted: ((Boolean) -> Unit)? = null
    ) {
        if (playbackGeneration.get() != gen) {
            cleanupIfOrphaned()
            onStarted?.invoke(false)
            return
        }

        val oldSoft: SoftwareAudioPlayer?
        val oldMp: MediaPlayer?
        synchronized(stateLock) {
            oldSoft = softPlayer
            softPlayer = null
            oldMp = mediaPlayer
            mediaPlayer = null
            usingSoftPlayer = true
            currentTrack = track
            currentCustomVolume = volume
            isPreparing = true
        }
        releasePlayers(oldSoft, oldMp)

        if (playbackGeneration.get() != gen) {
            cleanupIfOrphaned()
            onStarted?.invoke(false)
            return
        }

        val isExternal = isMusicExternal()
        val effectiveUsage = getMusicEffectiveUsage()
        val focusUsage = if (isExternal) appConfig.audioUsage else AudioAttributes.USAGE_MEDIA
        val vol = (volume ?: appConfig.musicVolume).coerceIn(0f, 1f)
        val outDeviceId = if (isExternal) appConfig.outputDeviceId else 0

        requestPlaybackAudioFocus(focusUsage, isOneShot)
        AmpManager.acquire(ctx, "music")

        val sp = SoftwareAudioPlayer(ctx)
        sp.onProgress = { cur, total ->
            handler.post { onProgress?.invoke(cur, total) }
        }
        sp.onComplete = {
            handler.post { handleTrackCompletion(gen) }
        }
        sp.onError = { msg ->
            AppLog.e(TAG, "Software decoder also failed: $msg")
            handler.post {
                if (playbackGeneration.get() == gen) {
                    synchronized(stateLock) {
                        if (softPlayer === sp) {
                            softPlayer = null
                        }
                        isPlaying = false
                        isPreparing = false
                        currentTrack = null
                        currentCustomVolume = null
                    }
                    if (isMusicExternal()) {
                        lastExternalAudioEndTime = System.currentTimeMillis()
                    }
                    AmpManager.release(ctx, "music")
                    releasePlaybackAudioFocus()
                    releaseFallbackWakeLock()
                    stopPlaybackService()
                    notifyPlayState(false)
                }
            }
        }

        synchronized(stateLock) {
            if (playbackGeneration.get() != gen) {
                cleanupIfOrphanedLocked()
                onStarted?.invoke(false)
                return
            }
            softPlayer = sp
            lastPlayStartTime = System.currentTimeMillis()
            sp.play(track.path, effectiveUsage, vol, outDeviceId)
            isPreparing = false
            isPlaying = true
        }

        val fgsStarted = startPlaybackService(track.name)
        if (!fgsStarted) {
            acquireFallbackWakeLock()
        } else {
            releaseFallbackWakeLock()
        }
        notifyTrackChanged(track, currentIndex)
        notifyPlayState(true)
        AppLog.i(TAG, "Fallback: software decode for ${track.name} (vol=$vol, customVolume=${volume != null}, fgs=$fgsStarted)")
        onStarted?.invoke(true)
    }

    private fun handleTrackCompletion(gen: Long) {
        if (playbackGeneration.get() != gen) return
        if (isOneShotPlayback) {
            AppLog.i(TAG, "One-shot playback completed for ${currentTrack?.name}, stopping cleanly")
            stop()
            onComplete?.invoke()
            return
        }

        val elapsed = System.currentTimeMillis() - lastPlayStartTime
        if (elapsed < 2000) {
            AppLog.w(TAG, "Track completed too quickly (${elapsed}ms), stopping to prevent loop")
            stop()
            onComplete?.invoke()
            return
        }
        when (playMode) {
            PlayMode.SINGLE -> {
                stop()
                onComplete?.invoke()
            }
            PlayMode.LIST_LOOP -> {
                onComplete?.invoke()
                playNext()
            }
            PlayMode.SINGLE_LOOP -> {
                if (usingSoftPlayer) {
                    softPlayer?.seekTo(0)
                } else {
                    mediaPlayer?.seekTo(0)
                    mediaPlayer?.start()
                }
            }
        }
    }

    fun togglePlayPause() {
        if (usingSoftPlayer) {
            val sp = softPlayer ?: return
            sp.togglePause()
            if (sp.isPaused) {
                isPlaying = false
                if (isMusicExternal()) lastExternalAudioEndTime = System.currentTimeMillis()
                AmpManager.release(ctx, "music")
                releasePlaybackAudioFocus()
                releaseFallbackWakeLock()
                stopPlaybackService()
                notifyPlayState(false)
            } else {
                val focusUsage = if (isMusicExternal()) appConfig.audioUsage else AudioAttributes.USAGE_MEDIA
                requestPlaybackAudioFocus(focusUsage, isOneShotPlayback)
                AmpManager.acquire(ctx, "music")
                isPlaying = true
                val trackName = currentTrack?.name ?: playlist.getOrNull(currentIndex)?.name ?: ""
                val fgsStarted = if (trackName.isNotEmpty()) startPlaybackService(trackName) else false
                if (!fgsStarted) acquireFallbackWakeLock() else releaseFallbackWakeLock()
                notifyPlayState(true)
            }
            return
        }
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            mp.pause()
            isPlaying = false
            if (isMusicExternal()) lastExternalAudioEndTime = System.currentTimeMillis()
            AmpManager.release(ctx, "music")
            releasePlaybackAudioFocus()
            releaseFallbackWakeLock()
            stopPlaybackService()
            notifyPlayState(false)
        } else {
            val focusUsage = if (isMusicExternal()) appConfig.audioUsage else AudioAttributes.USAGE_MEDIA
            requestPlaybackAudioFocus(focusUsage, isOneShotPlayback)
            AmpManager.acquire(ctx, "music")
            mp.start()
            isPlaying = true
            val trackName = currentTrack?.name ?: playlist.getOrNull(currentIndex)?.name ?: ""
            val fgsStarted = if (trackName.isNotEmpty()) startPlaybackService(trackName) else false
            if (!fgsStarted) acquireFallbackWakeLock() else releaseFallbackWakeLock()
            notifyPlayState(true)
            runOnMain { handler.post(progressRunnable) }
        }
    }

    fun setVolume(volume: Float) {
        if (isOneShotPlayback && currentCustomVolume != null) {
            // Current one-shot playback uses an independent volume; do not override with main slider
            return
        }
        val vol = volume.coerceIn(0f, 1f)
        try {
            if (usingSoftPlayer) softPlayer?.setVolume(vol)
            else mediaPlayer?.setVolume(vol, vol)
        } catch (_: Exception) { }
    }

    fun seekTo(positionMs: Int) {
        if (usingSoftPlayer) softPlayer?.seekTo(positionMs)
        else mediaPlayer?.seekTo(positionMs)
    }

    fun playNext() {
        if (playlist.isEmpty()) return
        isOneShotPlayback = false
        val next = if (currentIndex + 1 >= playlist.size) 0 else currentIndex + 1
        play(next)
    }

    fun playPrevious() {
        if (playlist.isEmpty()) return
        isOneShotPlayback = false
        val prev = if (currentIndex - 1 < 0) playlist.size - 1 else currentIndex - 1
        play(prev)
    }

    private fun releasePlayers(oldSoft: SoftwareAudioPlayer?, oldMp: MediaPlayer?) {
        oldSoft?.stop()
        releaseMediaPlayerQuietly(oldMp)
    }

    private fun releaseMediaPlayerQuietly(mp: MediaPlayer?) {
        mp?.let {
            try { if (it.isPlaying) it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
    }

    private fun cleanupIfOrphaned() {
        val orphaned = synchronized(stateLock) { !isPlaying && !isPreparing }
        if (orphaned) {
            AmpManager.release(ctx, "music")
            releasePlaybackAudioFocus()
            releaseFallbackWakeLock()
        }
    }

    private fun cleanupIfOrphanedLocked() {
        if (!isPlaying && !isPreparing) {
            AmpManager.release(ctx, "music")
            releasePlaybackAudioFocus()
            releaseFallbackWakeLock()
        }
    }

    fun stop() {
        playbackGeneration.incrementAndGet()
        val oldSoft: SoftwareAudioPlayer?
        val oldMp: MediaPlayer?
        val wasActive: Boolean
        synchronized(stateLock) {
            oldSoft = softPlayer
            softPlayer = null
            oldMp = mediaPlayer
            mediaPlayer = null
            wasActive = isPlaying || isPreparing
            isPlaying = false
            isPreparing = false
            usingSoftPlayer = false
            currentTrack = null
            currentCustomVolume = null
            isOneShotPlayback = false
        }
        runOnMain { handler.removeCallbacks(progressRunnable) }
        releasePlayers(oldSoft, oldMp)
        if (wasActive && isMusicExternal()) {
            lastExternalAudioEndTime = System.currentTimeMillis()
        }
        AmpManager.release(ctx, "music")
        releasePlaybackAudioFocus()
        releaseFallbackWakeLock()
        stopPlaybackService()
        notifyPlayState(false)
    }

    fun release() {
        stop()
    }

    fun clearCallbacks() {
        onTrackChanged = null
        onProgress = null
        onComplete = null
        onPlayStateChanged = null
    }

    val currentPosition: Int
        get() = try {
            if (usingSoftPlayer) softPlayer?.currentPosition ?: 0
            else mediaPlayer?.currentPosition ?: 0
        } catch (_: Exception) { 0 }

    val duration: Int
        get() = try {
            if (usingSoftPlayer) softPlayer?.duration ?: 0
            else mediaPlayer?.duration ?: 0
        } catch (_: Exception) { 0 }

    private fun findOutputDeviceById(id: Int): AudioDeviceInfo? {
        if (id <= 0) return null
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).find { it.id == id }
    }

    private fun requestPlaybackAudioFocus(usage: Int, isOneShot: Boolean): Boolean {
        val desiredGain = if (isOneShot) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }
        synchronized(focusLock) {
            if (playbackFocusRequest != null &&
                playbackFocusUsage == usage &&
                playbackFocusGain == desiredGain
            ) {
                return false
            }
            playbackFocusRequest?.let { old ->
                try {
                    audioManager.abandonAudioFocusRequest(old)
                } catch (_: Exception) {
                }
                playbackFocusRequest = null
                playbackFocusUsage = -1
                playbackFocusGain = -1
            }

            val attrsBuilder = AudioAttributes.Builder().setContentType(
                if (isOneShot) AudioAttributes.CONTENT_TYPE_SONIFICATION
                else AudioAttributes.CONTENT_TYPE_MUSIC
            )
            try {
                attrsBuilder.setUsage(usage)
            } catch (_: IllegalArgumentException) {
                AppLog.w(TAG, "AudioFocus usage=$usage not accepted, falling back to USAGE_MEDIA")
                attrsBuilder.setUsage(AudioAttributes.USAGE_MEDIA)
            }

            var reqHolder: AudioFocusRequest? = null
            val req = AudioFocusRequest.Builder(desiredGain)
                .setAudioAttributes(attrsBuilder.build())
                .setOnAudioFocusChangeListener { focusChange ->
                    AppLog.d(TAG, "Playback audio focus changed: $focusChange")
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        synchronized(focusLock) {
                            if (playbackFocusRequest === reqHolder) {
                                playbackFocusRequest = null
                                playbackFocusUsage = -1
                                playbackFocusGain = -1
                            }
                        }
                    }
                }
                .build()
            reqHolder = req

            val result = try {
                audioManager.requestAudioFocus(req)
            } catch (e: Exception) {
                AppLog.w(TAG, "requestAudioFocus failed for usage=$usage", e)
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }

            val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (granted) {
                playbackFocusRequest = req
                playbackFocusUsage = usage
                playbackFocusGain = desiredGain
            }
            AppLog.i(TAG, "Playback requestAudioFocus(usage=$usage, oneShot=$isOneShot): ${if (granted) "GRANTED" else "DENIED($result)"}")
            return granted
        }
    }

    private fun releasePlaybackAudioFocus() {
        synchronized(focusLock) {
            playbackFocusRequest?.let { req ->
                try {
                    audioManager.abandonAudioFocusRequest(req)
                    AppLog.d(TAG, "Playback audio focus released")
                } catch (_: Exception) {
                }
            }
            playbackFocusRequest = null
            playbackFocusUsage = -1
            playbackFocusGain = -1
        }
    }

    private fun acquireFallbackWakeLock() {
        synchronized(wakeLockLock) {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = fallbackWakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hey:QuickPlayback").apply {
                setReferenceCounted(false)
                fallbackWakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(FALLBACK_WAKELOCK_TIMEOUT_MS)
                AppLog.d(TAG, "Acquired fallback WakeLock (${FALLBACK_WAKELOCK_TIMEOUT_MS}ms)")
            }
        }
    }

    private fun releaseFallbackWakeLock() {
        synchronized(wakeLockLock) {
            try {
                fallbackWakeLock?.takeIf { it.isHeld }?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun startPlaybackService(trackName: String): Boolean {
        return try {
            MusicPlaybackService.start(ctx, trackName)
            true
        } catch (e: Exception) {
            AppLog.w(TAG, "Unable to start music foreground service (likely Android 12+ background restriction)", e)
            false
        }
    }

    private fun stopPlaybackService() {
        try {
            MusicPlaybackService.stop(ctx)
        } catch (_: Exception) {
        }
    }
}
