package io.github.kdroidfilter.composemediaplayer.vlc

import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import io.github.kdroidfilter.composemediaplayer.AudioTrack
import io.github.kdroidfilter.composemediaplayer.InitialPlayerState
import io.github.kdroidfilter.composemediaplayer.SubtitleTrack
import io.github.kdroidfilter.composemediaplayer.VideoMetadata
import io.github.kdroidfilter.composemediaplayer.VideoPlayerError
import io.github.kdroidfilter.composemediaplayer.VideoPlayerState
import io.github.kdroidfilter.composemediaplayer.util.formatTime
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scale of [VideoPlayerState.sliderPos] and [VideoPlayerState.seekTo]: permille of the media, as
 * every other backend in this library reports it (the interface KDoc's `0f..1f` is stale).
 */
private const val SLIDER_SCALE = 1000f

/**
 * How often libVLC's own counters are sampled while diagnostics are on. Two seconds keeps the trace
 * readable across a minute-long incident while still bracketing a stop to within one sample.
 */
private const val STATS_SAMPLE_MILLIS = 2_000L

/**
 * How often a *healthy* stream writes a counter line. The sampler still looks every
 * [STATS_SAMPLE_MILLIS], so the instant input stops is still caught within two seconds; this only
 * governs the heartbeat, which is what would otherwise fill the file during normal playback.
 */
private const val STATS_REPORT_MILLIS = 30_000L

/**
 * Per-media options for [VlcVideoPlayerState.openUri]. Empty today, and deliberately documented as
 * such: two plausible options were measured against an Xtream Codes catch-up archive whose input
 * stopped after 16-21 MB on every seeked replay, and **neither did anything**.
 *
 * - `:http-reconnect` — no reconnection ever happened: four dead sessions, zero resumed reads.
 * - `:prefetch-buffer-size=65536` — the 16 MiB default sat exactly where the input stopped, which
 *   looked conclusive; at 64 MiB the next replays still died at 13.0 MB and 20.3 MB. The option was
 *   accepted (no "option does not exist"), so the experiment did run.
 *
 * The real cause was on the application's side: a second connection (an availability probe) against
 * an account the panel limits to one, which the CDN answered by closing the stream — a packet
 * capture shows the `FIN` coming from the server while that probe was open. Nothing in libVLC's
 * options addresses that, which is why this list is empty rather than hopeful.
 */
private fun mediaOptionsFor(uri: String): Array<String> = emptyArray()

/** libVLC's "no track" id: what `setTrack` takes to turn a track off, and what `track()` reads back then. */
private const val TRACK_DISABLED = -1

/**
 * Language libVLC advertises for a track. Its descriptions read `"Track 1 - [English]"`, or plainly
 * `"English"` when the demuxer only knows a name — the bracketed part, when there is one, is the
 * language and the rest is libVLC's own numbering, which the UI supplies itself.
 */
internal fun trackLanguageOf(description: String?): String {
    val text = description?.trim().orEmpty()
    val open = text.lastIndexOf('[')
    val close = text.lastIndexOf(']')
    return if (open in 0 until close) text.substring(open + 1, close).trim() else text
}

private fun TrackDescription.asAudioTrack() = AudioTrack(
    label = description?.trim().orEmpty(),
    language = trackLanguageOf(description),
    id = id.toString(),
)

/**
 * [SubtitleTrack.src] is a URL for an external subtitle file; an embedded subpicture track has none,
 * so it carries libVLC's elementary-stream id instead — the handle `selectSubtitleTrack` hands back
 * to `libvlc_video_set_spu`. Nothing in this backend fetches `src`: libVLC's own video output
 * blends the subpictures into the frame.
 */
private fun TrackDescription.asSubtitleTrack() = SubtitleTrack(
    label = description?.trim().orEmpty(),
    language = trackLanguageOf(description),
    src = id.toString(),
)

/**
 * What the callback surface asks libVLC to hand it.
 *
 * [Packed] is BGRA at the source's own size — the long-standing shape, and the one where **libVLC
 * never draws subtitles**: a buffer the size of the source makes libVLC blend subpictures into the
 * *source* chroma, which under VideoToolbox is an opaque `CVPX` surface it has no blending routine
 * for, so the caption is dropped (docs/adr/0041-subtitles-blend-into-an-i420-surface.md).
 *
 * [Planar] asks for I420 slightly **larger** than the source. The extra pixels move the blend after
 * the display conversion, into a chroma `blend` can write to, so captions reach the frame; asking for
 * I420 rather than BGRA keeps libVLC on its plane-to-plane conversion route, which is what makes 4K
 * 10-bit hold full frame rate (24.0 fps / 0 lost, against 16.4 fps / 149 lost for a padded BGRA
 * buffer). Costs a YUV→RGB step, done on the GPU by [VlcVideoPlayerSurface].
 */
enum class VlcSurfaceFormat { Packed, Planar }

/** One decoded frame as three 8-bit planes, published by [VlcSurfaceFormat.Planar]. */
@Stable
class PlanarFrame(
    val y: ImageBitmap,
    val u: ImageBitmap,
    val v: ImageBitmap,
    val width: Int,
    val height: Int,
)

@Stable
class VlcVideoPlayerState(
    private val surfaceFormat: VlcSurfaceFormat = VlcSurfaceFormat.Packed,
) : VideoPlayerState {

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // --- Frame state (surface reads currentFrameState) ---
    private val _currentFrame = mutableStateOf<ImageBitmap?>(null)
    internal val currentFrameState: State<ImageBitmap?> = _currentFrame
    private val _currentPlanarFrame = mutableStateOf<PlanarFrame?>(null)
    internal val currentPlanarFrameState: State<PlanarFrame?> = _currentPlanarFrame
    // --- UI state ---
    override var hasMedia: Boolean by mutableStateOf(false)
    override var isPlaying: Boolean by mutableStateOf(false)
    override var isLoading: Boolean by mutableStateOf(false)
    override var error: VideoPlayerError? by mutableStateOf(null)
    override var sliderPos: Float by mutableStateOf(0f)
    override var userDragging: Boolean by mutableStateOf(false)
    override var loop: Boolean by mutableStateOf(false)
    override var isFullscreen: Boolean by mutableStateOf(false)
    override val metadata: VideoMetadata = VideoMetadata()

    private val _positionText = mutableStateOf("00:00")
    override val positionText: String get() = _positionText.value
    private val _durationText = mutableStateOf("00:00")
    override val durationText: String get() = _durationText.value
    private val _aspectRatio = mutableStateOf(16f / 9f)
    override val aspectRatio: Float get() = _aspectRatio.value

    /**
     * Last plausible media length in ms, or 0 while unknown. libVLC only knows the length once the
     * media is parsed — before that `status().length()` is 0, and for some containers the first
     * value it publishes is one the playhead later overruns. Scaling [sliderPos] by such a length
     * pins the bar at 100% seconds into a movie, so the length is kept here (fed by
     * `lengthChanged`, refreshed whenever the position passes it) instead of being re-read blind on
     * every tick.
     */
    @Volatile
    private var lengthMs: Long = 0L

    @Volatile private var timeMs = -1L
    override val currentTime: Double get() = timeMs / 1000.0

    override val leftLevel: Float = 0f
    override val rightLevel: Float = 0f

    private val _volume = mutableStateOf(1f)
    override var volume: Float
        get() = _volume.value
        set(value) {
            val v = value.coerceIn(0f, 1f)
            _volume.value = v
            pushVolume()
        }

    /**
     * Puts [_volume] on libVLC's audio output.
     *
     * Called on every assignment **and again once the new media is actually running**, because
     * `libvlc_audio_set_volume` has nowhere to write until the audio output of that media exists:
     * before then it fails and the value is simply lost, and the media starts at libVLC's own
     * 100 %. That is the whole of the "the slider shows 20 %, the sound is full" bug — the host
     * app's volume is correct, it just never reached the output of the media that replaced the
     * one it was set on (Okamp.tv task 184).
     */
    private fun pushVolume() {
        player.submit { setVolume((_volume.value * 100).toInt()) }
    }

    /**
     * What libVLC's audio output is *actually* at, in percent, or `-1` when it has none to answer
     * for. The only way to tell a level that was requested from one that was applied — [volume]
     * reports the request and says nothing about whether it survived the media it was set on.
     */
    internal val nativeVolumePercent: Int get() = player.query { volume() }.get()

    private val _speed = mutableStateOf(1f)
    override var playbackSpeed: Float
        get() = _speed.value
        set(value) {
            val v = value.coerceIn(0.5f, 2f)
            _speed.value = v
            player.submit { rate(v) }
        }

    // --- Tracks ---
    //
    // Both lists are read back from libVLC rather than remembered from what we asked for: the
    // demuxer is the only thing that knows which elementary streams a stream really carries, and on
    // a live HLS feed they appear after playback has started (see [refreshTracks]).
    //
    // Subtitles are libVLC's *subpictures*, blended into the video buffer by the video output
    // itself — nothing in this backend has to draw them, which is why `subtitleTextStyle` /
    // `subtitleBackgroundColor` below stay decorative here.

    private val _audioTracks = mutableStateOf<List<AudioTrack>>(emptyList())
    override val availableAudioTracks: List<AudioTrack> get() = _audioTracks.value
    override var currentAudioTrack: AudioTrack? by mutableStateOf(null)

    override var subtitlesEnabled: Boolean by mutableStateOf(false)
    override var currentSubtitleTrack: SubtitleTrack? by mutableStateOf(null)
    // Observable list: the track panel is recomposed by it appearing, seconds after the stream opened.
    override val availableSubtitleTracks: MutableList<SubtitleTrack> = mutableStateListOf()
    override var subtitleTextStyle: TextStyle by mutableStateOf(
        TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Normal, textAlign = TextAlign.Center)
    )
    override var subtitleBackgroundColor: Color by mutableStateOf(Color.Black.copy(alpha = 0.5f))

    override fun selectAudioTrack(track: AudioTrack?) {
        val id = track?.id?.toIntOrNull() ?: return
        currentAudioTrack = track
        player.submit { selectAudio(id) }
    }

    override fun selectSubtitleTrack(track: SubtitleTrack?) {
        if (track == null) {
            disableSubtitles()
            return
        }
        currentSubtitleTrack = track
        subtitlesEnabled = true
        val id = track.src.toIntOrNull() ?: return
        player.submit { selectSubtitle(id) }
    }

    override fun disableSubtitles() {
        subtitlesEnabled = false
        currentSubtitleTrack = null
        player.submit { selectSubtitle(TRACK_DISABLED) }
    }

    /**
     * Re-reads both track lists from libVLC. Called on every event that can change them — the
     * lists are empty until the media is playing, and HLS renditions keep arriving after that.
     *
     * Read on the player command thread after the native event has returned.
     */
    private fun refreshTracks() {
        player.submit {
            val audioTracks = audioTracks().map { it.asAudioTrack() }
            val audioId = audioId()
            val subtitleTracks = subtitles().map { it.asSubtitleTrack() }
            val subtitleId = subtitleId()

            onUi {
                _audioTracks.value = audioTracks
                currentAudioTrack = audioTracks.firstOrNull { it.id == audioId.toString() }
                availableSubtitleTracks.clear()
                availableSubtitleTracks.addAll(subtitleTracks)
                currentSubtitleTrack = subtitleTracks.firstOrNull { it.src == subtitleId.toString() }
                subtitlesEnabled = currentSubtitleTrack != null
            }
        }
    }

    private fun clearTracks() {
        _audioTracks.value = emptyList()
        currentAudioTrack = null
        availableSubtitleTracks.clear()
        currentSubtitleTrack = null
        subtitlesEnabled = false
    }

    private val player = VlcPlayer(
        VlcNativeInit.factory(),
        VlcVideoOutput(surfaceFormat, dimensions = ::onDimensions, displayFrame = ::onFrame),
        ::onEvent,
    )

    private var waitingForOutput = false

    /** Runs on the command thread. Only immutable event values cross to Main. */
    private fun onEvent(type: Int, ms: Long, cache: Float) {
        when (type) {
            LibVlc.PLAYING -> {
                waitingForOutput = true
                pushVolume()
                refreshTracks()
                onUi { hasMedia = true; isPlaying = true; isLoading = false; error = null }
            }
            LibVlc.ES_ADDED, LibVlc.ES_DELETED, LibVlc.ES_SELECTED -> refreshTracks()
            LibVlc.PAUSED, LibVlc.STOPPED -> onUi { isPlaying = false }
            LibVlc.BUFFERING -> onUi { if (isPlaying) isLoading = cache < 100f }
            LibVlc.ERROR -> onUi {
                isLoading = false
                error = VideoPlayerError.SourceError("libVLC could not play this media")
            }
            LibVlc.LENGTH -> onUi { updateLength(ms) }
            LibVlc.TIME -> {
                // A late audio output can miss PLAYING. Reapply once when its clock advances.
                if (waitingForOutput) {
                    waitingForOutput = false
                    pushVolume()
                }
                timeMs = ms
                val length = if (lengthMs <= ms) player.length() else lengthMs
                val position = if (length <= ms) player.position() else 0f
                onTime(ms, length, position)
            }
            LibVlc.END -> onUi {
                if (loop) {
                    player.submit { seek(0f); play() }
                } else {
                    isPlaying = false
                    // A replay without a length also ends when a seek drops its connection.
                    if (lengthMs > 0) sliderPos = SLIDER_SCALE
                }
            }
        }
    }

    private fun onTime(newTime: Long, length: Long, position: Float) = onUi {
        if (userDragging) return@onUi
        _positionText.value = formatTime(newTime / 1000.0)
        // A length the playhead has already passed is a pre-parse/under-reported one: ask
        // libVLC again rather than scale by it.
        if (lengthMs <= newTime) updateLength(length)
        sliderPos = if (lengthMs > newTime) {
            (newTime.toFloat() / lengthMs * SLIDER_SCALE).coerceIn(0f, SLIDER_SCALE)
        } else {
            // No usable length: libVLC publishes none for an MPEG-TS served over HTTP byte
            // ranges (an Xtream Codes catch-up window, measured 2026-08-02 — `length()` stays
            // 0 for the whole replay while `isSeekable` is true and seeking works). Scaling
            // by that 0 is a division the branch above simply skipped, which left the bar
            // pinned wherever it was last written and made the playhead unreadable.
            //
            // `position()` is the demuxer's own 0..1 progress, maintained from the byte
            // offset and independent of any duration — measured accurate to 0.1% of the
            // permille asked for on exactly that media, so it is the right fallback rather
            // than a guess. The bar becomes usable; `durationText` stays "00:00", honestly
            // reporting that nobody knows the length.
            (position * SLIDER_SCALE).coerceIn(0f, SLIDER_SCALE)
        }
    }

    private inline fun onUi(crossinline block: () -> Unit) { uiScope.launch { block() } }

    /** Publishes a new media length (ms, `<= 0` meaning "not known yet"). Main thread only. */
    private fun updateLength(newLength: Long) {
        val len = newLength.coerceAtLeast(0L)
        if (len == lengthMs) return
        lengthMs = len
        metadata.duration = len.takeIf { it > 0 }
        _durationText.value = formatTime(len / 1000.0)
    }

    private fun onDimensions(w: Int, h: Int) = onUi {
        if (w > 0 && h > 0) {
            _aspectRatio.value = w.toFloat() / h.toFloat()
            metadata.width = w
            metadata.height = h
        }
    }

    val framesReceived = AtomicInteger()
    val framesPublished = AtomicInteger()

    private fun onFrame(frame: VlcVideoOutput.Frame) {
        framesReceived.incrementAndGet()
        val pool = frame.pool
        if (!pool.offer(frame)) return
        onUi {
            val picture = pool.publish()
            fun image(index: Int) = picture.planes[index].bitmap.asComposeImageBitmap()
            if (surfaceFormat == VlcSurfaceFormat.Packed) {
                _currentFrame.value = image(0)
            } else {
                _currentPlanarFrame.value = PlanarFrame(image(0), image(1), image(2), picture.width, picture.height)
            }
            framesPublished.incrementAndGet()
        }
    }

    override fun openUri(uri: String, initializeplayerState: InitialPlayerState) {
        isLoading = true
        error = null
        // Nothing is known about the new media yet; carrying the previous one's length over would
        // scale the bar against the wrong movie until the first lengthChanged arrives.
        lengthMs = 0L
        metadata.duration = null
        // Same reason for the track lists: the previous media's renditions are not this one's, and
        // offering them would let the user pick an id the new demuxer has never heard of.
        clearTracks()
        sliderPos = 0f
        _positionText.value = formatTime(0.0)
        _durationText.value = formatTime(0.0)
        startStatsSampling()
        player.submit {
            timeMs = -1L
            setVolume((_volume.value * 100).toInt())
            if (!open(uri, mediaOptionsFor(uri))) {
                onUi { isLoading = false; error = VideoPlayerError.SourceError("Failed to open media") }
            } else if (initializeplayerState == InitialPlayerState.PAUSE) pause(true)
        }
    }

    /**
     * Samples libVLC's own input/demux/vout counters into [VlcNativeInit.nativeLogListener], while a
     * media is open and only when a listener is installed.
     *
     * These numbers answer the one question the player API cannot: when playback stops, had the
     * bytes stopped arriving *first*? A stream the server closed shows `read` flat while pictures
     * keep being displayed from the buffer; a pipeline stuck behind its own video output shows both
     * flat with `lost` climbing. libVLC reports a clean end-of-stream identically in both cases —
     * `playing=false`, no error, no log line (measured 2026-08-16).
     */
    private var statsJob: Job? = null

    private fun startStatsSampling() {
        statsJob?.cancel()
        val report = VlcNativeInit.nativeLogListener ?: return
        statsJob = ioScope.launch {
            var lastInput = 0
            var lastDemux = 0
            var lastShown = 0
            var lastLost = 0
            var millisSinceReport = 0L
            var wasStalled = false
            while (isActive) {
                delay(STATS_SAMPLE_MILLIS)
                millisSinceReport += STATS_SAMPLE_MILLIS
                val stats = runCatching { player.query { statistics() }.get() }.getOrNull() ?: continue
                val input = stats.inputBytesRead
                val demux = stats.demuxBytesRead
                val shown = stats.picturesDisplayed
                val lost = stats.picturesLost
                val readDelta = input - lastInput
                val stalled = readDelta == 0
                // Sampled at [STATS_SAMPLE_MILLIS] but only *written* when it says something: the
                // heartbeat, the moment input stops, the moment it comes back, or dropped pictures.
                // A stream that simply works costs one line every [STATS_REPORT_MILLIS].
                val notable = stalled != wasStalled || lost > lastLost
                if (notable || millisSinceReport >= STATS_REPORT_MILLIS) {
                    val prefix = when {
                        stalled && !wasStalled -> "INPUT STOPPED "
                        !stalled && wasStalled -> "input resumed "
                        else -> ""
                    }
                    report(
                        "STATS",
                        "input",
                        prefix +
                            "read=+${readDelta}B bitrate=${(stats.inputBitrate * 8000).toInt()}kbps " +
                            "demux=+${demux - lastDemux}B corrupt=${stats.demuxCorrupted} " +
                            "disc=${stats.demuxDiscontinuity} shown=+${shown - lastShown} " +
                            "lost=+${lost - lastLost}",
                    )
                    millisSinceReport = 0L
                }
                wasStalled = stalled
                lastInput = input
                lastDemux = demux
                lastShown = shown
                lastLost = lost
            }
        }
    }

    override fun openFile(file: PlatformFile, initializeplayerState: InitialPlayerState) =
        openUri(file.file.path, initializeplayerState)

    override fun play() { player.submit { pause(false) } }
    override fun pause() { player.submit { pause(true) } }
    override fun stop() {
        statsJob?.cancel()
        player.submit {
            stop()
            timeMs = -1L
        }
        hasMedia = false
        isPlaying = false
    }

    override fun seekTo(value: Float) {
        val pos = (value / SLIDER_SCALE).coerceIn(0f, 1f)
        sliderPos = value
        player.submit { seek(pos) }
    }

    override fun toggleFullscreen() { isFullscreen = !isFullscreen }
    override fun clearError() { error = null }

    override fun dispose() {
        ioScope.cancel()
        uiScope.cancel()
        player.release()
        isPlaying = false
        hasMedia = false
        _currentFrame.value = null
        _currentPlanarFrame.value = null
    }
}
