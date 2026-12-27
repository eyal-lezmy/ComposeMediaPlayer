@file:OptIn(ExperimentalForeignApi::class)

package io.github.kdroidfilter.composemediaplayer.vlc

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import cocoapods.MobileVLCKit.VLCMedia
import cocoapods.MobileVLCKit.VLCMediaPlayer
import cocoapods.MobileVLCKit.VLCMediaPlayerDelegateProtocol
import cocoapods.MobileVLCKit.VLCMediaPlayerState
import io.github.kdroidfilter.composemediaplayer.AudioTrack
import io.github.kdroidfilter.composemediaplayer.InitialPlayerState
import io.github.kdroidfilter.composemediaplayer.SubtitleTrack
import io.github.kdroidfilter.composemediaplayer.VideoMetadata
import io.github.kdroidfilter.composemediaplayer.VideoPlayerError
import io.github.kdroidfilter.composemediaplayer.VideoPlayerState
import io.github.kdroidfilter.composemediaplayer.util.formatTime
import io.github.kdroidfilter.composemediaplayer.util.getUri
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.useContents
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionModeMoviePlayback
import platform.AVFAudio.setActive
import platform.Foundation.NSBundle
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIColor
import platform.UIKit.UIView
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSEC_PER_MSEC
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time

/** Scale of `sliderPos` and `seekTo`: permille of the media, as in every other backend. */
private const val SLIDER_SCALE = 1000f

/** libVLC's "no track" index. */
private const val TRACK_DISABLED = -1

/** How often a disposed player is checked for having stopped, before it is let go. */
private const val RELEASE_POLL_MILLIS = 50L

/**
 * A [VideoPlayerState] backed by the vendored MobileVLCKit, for the containers AVFoundation cannot
 * open (Matroska above all). The iOS counterpart of the desktop `VlcVideoPlayerState`.
 *
 * libVLC draws into [videoView] itself, subtitles included, so nothing here handles frames.
 * MobileVLCKit delivers its delegate calls on the main queue; use this class from the main thread.
 */
@Stable
class VlcKitVideoPlayerState : VideoPlayerState {

    /** The one view libVLC renders into. Surfaces host it; it outlives each of them. */
    internal val videoView = UIView().apply {
        backgroundColor = UIColor.blackColor
        // libVLC adds gesture recognizers to its own subview, which would take the overlay's taps.
        userInteractionEnabled = false
    }

    private val player = VLCMediaPlayer()

    // `VLCMediaPlayer.delegate` is weak: this reference is what keeps it alive.
    private val delegate = PlayerDelegate(::onStateChanged, ::onTimeChanged)

    private var disposed = false
    private var ended = false
    private var pauseOnceOpened = false
    private var resumeOnForeground = false
    private var videoTrackBeforeBackground: Int? = null
    private var lengthMs = 0L

    override var hasMedia: Boolean by mutableStateOf(false)
        private set
    override var isPlaying: Boolean by mutableStateOf(false)
        private set
    override var isLoading: Boolean by mutableStateOf(false)
        private set
    override var error: VideoPlayerError? by mutableStateOf(null)
        private set
    override var sliderPos: Float by mutableStateOf(0f)
    override var userDragging: Boolean by mutableStateOf(false)
    override var loop: Boolean by mutableStateOf(false)
    override var isFullscreen: Boolean by mutableStateOf(false)
    override val metadata: VideoMetadata = VideoMetadata()
    override var positionText: String by mutableStateOf(formatTime(0f))
        private set
    override var durationText: String by mutableStateOf(formatTime(0f))
        private set
    override var aspectRatio: Float by mutableStateOf(16f / 9f)
        private set

    override val currentTime: Double get() = timeMs() / 1000.0

    override val leftLevel: Float = 0f
    override val rightLevel: Float = 0f

    private var requestedVolume by mutableStateOf(1f)
    override var volume: Float
        get() = requestedVolume
        set(value) {
            requestedVolume = value.coerceIn(0f, 1f)
            pushVolume()
        }

    private var requestedSpeed by mutableStateOf(1f)
    override var playbackSpeed: Float
        get() = requestedSpeed
        set(value) {
            requestedSpeed = value.coerceIn(0.5f, 2f)
            player.rate = requestedSpeed
        }

    // --- Tracks: read back from libVLC, which only knows them once the media is playing ---

    override var availableAudioTracks: List<AudioTrack> by mutableStateOf(emptyList())
        private set
    override var currentAudioTrack: AudioTrack? by mutableStateOf(null)
        private set

    override var subtitlesEnabled: Boolean by mutableStateOf(false)
    override var currentSubtitleTrack: SubtitleTrack? by mutableStateOf(null)
    override val availableSubtitleTracks: MutableList<SubtitleTrack> = mutableStateListOf()

    // Decorative here: libVLC styles and draws the captions.
    override var subtitleTextStyle: TextStyle by mutableStateOf(
        TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Normal, textAlign = TextAlign.Center)
    )
    override var subtitleBackgroundColor: Color by mutableStateOf(Color.Black.copy(alpha = 0.5f))

    // Off screen, libVLC must not render. With the `audio` background mode the sound goes on and only
    // the picture stops; without it iOS suspends the app, so playback has to pause.
    private val playsInBackground: Boolean =
        (NSBundle.mainBundle.objectForInfoDictionaryKey("UIBackgroundModes") as? List<*>)
            ?.contains("audio") == true

    private val lifecycleObservers = listOf(
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidEnterBackgroundNotification, null, null,
        ) { _ ->
            if (playsInBackground) {
                videoTrackBeforeBackground = player.currentVideoTrackIndex
                player.currentVideoTrackIndex = TRACK_DISABLED
            } else {
                resumeOnForeground = isPlaying
                if (isPlaying) player.pause()
            }
        },
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationWillEnterForegroundNotification, null, null,
        ) { _ ->
            videoTrackBeforeBackground?.let { track ->
                player.currentVideoTrackIndex = track
                // A decoder started between two key frames shows garbage until the next one. Seeking
                // to where playback already is makes libVLC start from the key frame before it.
                player.position = player.position
            }
            videoTrackBeforeBackground = null
            if (resumeOnForeground) play()
            resumeOnForeground = false
        },
    )

    init {
        player.delegate = delegate
        player.drawable = videoView
    }

    override fun openUri(uri: String, initializeplayerState: InitialPlayerState) {
        if (disposed) return
        error = null
        ended = false
        lengthMs = 0L
        metadata.duration = null
        clearTracks()
        sliderPos = 0f
        positionText = formatTime(0f)
        durationText = formatTime(0f)

        // Foundation accepts an empty or scheme-less string, which libVLC would silently not open.
        val url = NSURL.URLWithString(uri)?.takeIf { it.scheme != null }
        if (url == null) {
            isLoading = false
            error = VideoPlayerError.SourceError("Not a valid URL")
            return
        }
        configureAudioSession()
        isLoading = true
        pauseOnceOpened = initializeplayerState == InitialPlayerState.PAUSE
        player.media = VLCMedia(uRL = url)
        player.play()
    }

    override fun openFile(file: PlatformFile, initializeplayerState: InitialPlayerState) =
        openUri(file.getUri(), initializeplayerState)

    override fun play() {
        pauseOnceOpened = false
        if (ended) restart() else player.play()
    }

    override fun pause() {
        resumeOnForeground = false
        player.pause()
    }

    override fun stop() {
        player.stop()
        hasMedia = false
        isPlaying = false
        isLoading = false
    }

    override fun seekTo(value: Float) {
        sliderPos = value.coerceIn(0f, SLIDER_SCALE)
        player.position = sliderPos / SLIDER_SCALE
    }

    override fun toggleFullscreen() {
        isFullscreen = !isFullscreen
    }

    override fun clearError() {
        error = null
    }

    override fun selectAudioTrack(track: AudioTrack?) {
        val index = track?.id?.toIntOrNull() ?: return
        currentAudioTrack = track
        player.currentAudioTrackIndex = index
    }

    override fun selectSubtitleTrack(track: SubtitleTrack?) {
        if (track == null) {
            disableSubtitles()
            return
        }
        currentSubtitleTrack = track
        subtitlesEnabled = true
        track.src.toIntOrNull()?.let { player.currentVideoSubTitleIndex = it }
    }

    override fun disableSubtitles() {
        subtitlesEnabled = false
        currentSubtitleTrack = null
        player.currentVideoSubTitleIndex = TRACK_DISABLED
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        lifecycleObservers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        player.delegate = null
        player.stop()
        hasMedia = false
        isPlaying = false
        isLoading = false
        releaseOnceStopped(player)
    }

    private fun onStateChanged() {
        if (disposed) return
        when (player.state) {
            VLCMediaPlayerState.VLCMediaPlayerStateOpening -> isLoading = true
            // MobileVLCKit 3 often stays in this state while it plays, so it only means "loading"
            // until the next time change (see [onTimeChanged]).
            VLCMediaPlayerState.VLCMediaPlayerStateBuffering -> {
                if (player.playing) onPlaying()
                if (isPlaying || !hasMedia) isLoading = true
            }
            VLCMediaPlayerState.VLCMediaPlayerStatePlaying -> {
                onPlaying()
                isLoading = false
            }
            VLCMediaPlayerState.VLCMediaPlayerStatePaused -> {
                isPlaying = false
                isLoading = false
            }
            VLCMediaPlayerState.VLCMediaPlayerStateESAdded -> refreshTracks()
            VLCMediaPlayerState.VLCMediaPlayerStateEnded -> onEnded()
            VLCMediaPlayerState.VLCMediaPlayerStateStopped -> {
                isPlaying = false
                isLoading = false
            }
            VLCMediaPlayerState.VLCMediaPlayerStateError -> {
                isPlaying = false
                isLoading = false
                error = VideoPlayerError.SourceError("libVLC could not play this media")
            }
            else -> Unit
        }
    }

    private fun onPlaying() {
        if (isPlaying) return
        hasMedia = true
        isPlaying = true
        error = null
        ended = false
        // The audio output of this media exists only now: a level or rate set earlier was lost.
        pushVolume()
        if (requestedSpeed != 1f) player.rate = requestedSpeed
        refreshTracks()
        if (pauseOnceOpened) {
            pauseOnceOpened = false
            player.pause()
        }
    }

    private fun onTimeChanged() {
        if (disposed || ended) return
        if (player.playing) {
            onPlaying()
            isLoading = false
        }
        updateLength()
        updateDimensions()
        if (userDragging) return
        val time = timeMs()
        positionText = formatTime(time / 1000f)
        sliderPos = if (lengthMs > time) {
            time.toFloat() / lengthMs * SLIDER_SCALE
        } else {
            // No usable length: the demuxer's own progress is the only one there is.
            (player.position * SLIDER_SCALE).coerceIn(0f, SLIDER_SCALE)
        }
    }

    private fun onEnded() {
        ended = true
        isLoading = false
        if (loop) {
            restart()
            return
        }
        isPlaying = false
        // Without a length this event also means "the connection dropped": leave the bar in place.
        if (lengthMs > 0) sliderPos = SLIDER_SCALE
    }

    /** libVLC 3 only plays an ended media again once it has been stopped. */
    private fun restart() {
        ended = false
        isPlaying = false
        isLoading = true
        player.stop()
        player.play()
    }

    private fun timeMs(): Long = player.time?.intValue?.toLong()?.coerceAtLeast(0L) ?: 0L

    private fun updateLength() {
        val length = player.media?.length?.intValue?.toLong()?.coerceAtLeast(0L) ?: 0L
        if (length == lengthMs) return
        lengthMs = length
        metadata.duration = length.takeIf { it > 0 }
        durationText = formatTime(length / 1000f)
    }

    private fun updateDimensions() {
        player.videoSize.useContents {
            if (width <= 0 || height <= 0) return
            metadata.width = width.toInt()
            metadata.height = height.toInt()
            aspectRatio = (width / height).toFloat()
        }
    }

    private fun pushVolume() {
        player.audio?.volume = (requestedVolume * 100).toInt()
    }

    private fun refreshTracks() {
        val audio = tracks(player.audioTrackIndexes, player.audioTrackNames).map { (id, name) ->
            AudioTrack(label = name, language = vlcTrackLanguage(name), id = id.toString())
        }
        availableAudioTracks = audio
        currentAudioTrack = audio.firstOrNull { it.id == player.currentAudioTrackIndex.toString() }

        val subtitles = tracks(player.videoSubTitlesIndexes, player.videoSubTitlesNames).map { (id, name) ->
            // An embedded track has no URL: `src` carries libVLC's index, as on desktop.
            SubtitleTrack(label = name, language = vlcTrackLanguage(name), src = id.toString())
        }
        availableSubtitleTracks.clear()
        availableSubtitleTracks.addAll(subtitles)
        currentSubtitleTrack = subtitles.firstOrNull { it.src == player.currentVideoSubTitleIndex.toString() }
        subtitlesEnabled = currentSubtitleTrack != null
    }

    /** Pairs indexes with names, without libVLC's own "Disable" entry (index -1). */
    private fun tracks(indexes: List<*>?, names: List<*>?): List<Pair<Int, String>> =
        indexes.orEmpty().zip(names.orEmpty()).mapNotNull { (index, name) ->
            val id = (index as? NSNumber)?.intValue ?: (index as? Number)?.toInt()
            id?.takeIf { it >= 0 }?.let { it to name.toString().trim() }
        }

    private fun clearTracks() {
        availableAudioTracks = emptyList()
        currentAudioTrack = null
        availableSubtitleTracks.clear()
        currentSubtitleTrack = null
        subtitlesEnabled = false
    }

    private fun configureAudioSession() {
        val session = AVAudioSession.sharedInstance()
        session.setCategory(
            AVAudioSessionCategoryPlayback, mode = AVAudioSessionModeMoviePlayback, options = 0u, error = null,
        )
        session.setActive(true, error = null)
    }
}

/**
 * Keeps [player] referenced until it has stopped. `stop()` is asynchronous in MobileVLCKit 3.7, and
 * its `dealloc` requires a stopped player.
 */
private fun releaseOnceStopped(player: VLCMediaPlayer) {
    val state = player.state
    if (state == VLCMediaPlayerState.VLCMediaPlayerStateStopped) return
    dispatch_after(
        dispatch_time(DISPATCH_TIME_NOW, RELEASE_POLL_MILLIS * NSEC_PER_MSEC.toLong()),
        dispatch_get_main_queue(),
    ) { releaseOnceStopped(player) }
}

/** `"Track 1 - [English]"` is libVLC's description of an English track; a bare name is kept whole. */
internal fun vlcTrackLanguage(description: String): String {
    val open = description.lastIndexOf('[')
    val close = description.lastIndexOf(']')
    return if (open in 0 until close) description.substring(open + 1, close).trim() else description.trim()
}

private class PlayerDelegate(
    private val onStateChanged: () -> Unit,
    private val onTimeChanged: () -> Unit,
) : NSObject(), VLCMediaPlayerDelegateProtocol {
    @ObjCSignatureOverride
    override fun mediaPlayerStateChanged(aNotification: NSNotification) = onStateChanged()

    @ObjCSignatureOverride
    override fun mediaPlayerTimeChanged(aNotification: NSNotification) = onTimeChanged()
}
