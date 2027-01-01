package io.github.kdroidfilter.composemediaplayer.vlc

import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference

/**
 * VideoLAN 3.0.18, include/vlc/{libvlc,libvlc_media,libvlc_media_player,libvlc_events}.h.
 * All handles are opaque. libvlc_time_t is int64_t (also on Windows).
 */
internal interface LibVlc : Library {
    fun libvlc_new(argc: Int, argv: Array<String>): Pointer?
    fun libvlc_release(instance: Pointer)
    fun libvlc_errmsg(): String?
    fun libvlc_log_set(instance: Pointer, log: Log, data: Pointer?)
    fun libvlc_log_unset(instance: Pointer)
    fun libvlc_log_get_context(ctx: Pointer, module: PointerByReference, file: Pointer?, line: Pointer?)

    fun libvlc_media_new_location(instance: Pointer, mrl: String): Pointer?
    fun libvlc_media_new_path(instance: Pointer, path: String): Pointer?
    fun libvlc_media_add_option(media: Pointer, option: String)
    fun libvlc_media_get_stats(media: Pointer, stats: Stats): Int
    fun libvlc_media_release(media: Pointer)

    fun libvlc_media_player_new(instance: Pointer): Pointer?
    fun libvlc_media_player_release(player: Pointer)
    fun libvlc_media_player_set_media(player: Pointer, media: Pointer)
    fun libvlc_media_player_get_media(player: Pointer): Pointer?
    fun libvlc_media_player_play(player: Pointer): Int
    fun libvlc_media_player_set_pause(player: Pointer, pause: Int)
    fun libvlc_media_player_stop(player: Pointer)
    fun libvlc_media_player_set_rate(player: Pointer, rate: Float): Int
    fun libvlc_media_player_get_time(player: Pointer): Long
    fun libvlc_media_player_set_time(player: Pointer, time: Long)
    fun libvlc_media_player_get_length(player: Pointer): Long
    fun libvlc_media_player_get_position(player: Pointer): Float
    fun libvlc_media_player_set_position(player: Pointer, position: Float)
    fun libvlc_media_player_is_seekable(player: Pointer): Int

    fun libvlc_audio_get_volume(player: Pointer): Int
    fun libvlc_audio_set_volume(player: Pointer, volume: Int): Int
    fun libvlc_audio_get_track(player: Pointer): Int
    fun libvlc_audio_set_track(player: Pointer, id: Int): Int
    fun libvlc_audio_get_track_description(player: Pointer): Pointer?
    fun libvlc_video_get_spu(player: Pointer): Int
    fun libvlc_video_set_spu(player: Pointer, id: Int): Int
    fun libvlc_video_get_spu_description(player: Pointer): Pointer?
    fun libvlc_track_description_list_release(head: Pointer)

    fun libvlc_media_player_event_manager(player: Pointer): Pointer
    fun libvlc_event_attach(manager: Pointer, type: Int, callback: Event, data: Pointer?): Int
    fun libvlc_event_detach(manager: Pointer, type: Int, callback: Event, data: Pointer?)
    fun libvlc_video_set_callbacks(player: Pointer, lock: Lock, unlock: Pointer?, display: Display, data: Pointer?)
    fun libvlc_video_set_format_callbacks(player: Pointer, setup: Setup, cleanup: Cleanup)

    // The plugin matrix reads S16N PCM. The application leaves audio to libVLC.
    fun libvlc_audio_set_callbacks(
        player: Pointer, play: Audio, pause: Pointer?, resume: Pointer?, flush: Pointer?, drain: Pointer?, data: Pointer?,
    )
    fun libvlc_audio_set_format(player: Pointer, format: String, rate: Int, channels: Int)

    fun interface Log : Callback {
        fun invoke(data: Pointer?, level: Int, ctx: Pointer, format: Pointer, args: Pointer?)
    }
    fun interface Event : Callback { fun invoke(event: Pointer, data: Pointer?) }
    fun interface Setup : Callback {
        fun invoke(data: Pointer, chroma: Pointer, w: Pointer, h: Pointer, pitches: Pointer, lines: Pointer): Int
    }
    fun interface Cleanup : Callback { fun invoke(data: Pointer) }
    fun interface Lock : Callback { fun invoke(data: Pointer, planes: Pointer): Pointer? }
    fun interface Display : Callback { fun invoke(data: Pointer, picture: Pointer) }
    fun interface Audio : Callback { fun invoke(data: Pointer?, samples: Pointer, count: Int, pts: Long) }

    @Structure.FieldOrder("id", "name", "next")
    class Track(pointer: Pointer) : Structure(pointer) {
        @JvmField var id = 0
        @JvmField var name: Pointer? = null
        @JvmField var next: Pointer? = null
        init { read() }
    }

    @Structure.FieldOrder(
        "inputBytesRead", "inputBitrate", "demuxBytesRead", "demuxBitrate", "demuxCorrupted",
        "demuxDiscontinuity", "decodedVideo", "decodedAudio", "picturesDisplayed", "picturesLost",
        "playedAudio", "lostAudio", "sentPackets", "sentBytes", "sendBitrate",
    )
    class Stats : Structure() {
        @JvmField var inputBytesRead = 0
        @JvmField var inputBitrate = 0f
        @JvmField var demuxBytesRead = 0
        @JvmField var demuxBitrate = 0f
        @JvmField var demuxCorrupted = 0
        @JvmField var demuxDiscontinuity = 0
        @JvmField var decodedVideo = 0
        @JvmField var decodedAudio = 0
        @JvmField var picturesDisplayed = 0
        @JvmField var picturesLost = 0
        @JvmField var playedAudio = 0
        @JvmField var lostAudio = 0
        @JvmField var sentPackets = 0
        @JvmField var sentBytes = 0
        @JvmField var sendBitrate = 0f
    }

    companion object {
        const val BUFFERING = 0x103
        const val PLAYING = 0x104
        const val PAUSED = 0x105
        const val STOPPED = 0x106
        const val END = 0x109
        const val ERROR = 0x10a
        const val TIME = 0x10b
        const val LENGTH = 0x111
        const val ES_ADDED = 0x114
        const val ES_DELETED = 0x115
        const val ES_SELECTED = 0x116
    }
}

/**
 * Keeps the calling native thread attached to the JVM between two calls, instead of attaching and
 * detaching around each. For the picture callbacks only: they run up to 150 times a second.
 *
 * JNA does **not** detach such a thread when it exits. Its `Thread` then stays in the JVM for good,
 * and libVLC makes a new video output thread per media: 45 channel changes left 39 dead ones behind
 * (measured 2027-01-01). Whoever uses this owes a [detachOnReturn] in that thread's last callback,
 * which is why the event and log callbacks, called from any thread at any time, must not.
 */
internal fun <T : Callback> T.attached(): T = apply {
    Native.setCallbackThreadInitializer(this, CallbackThreadInitializer(true, false))
}

/** Undoes [attached] for the current thread, once the callback it is called from has returned. */
internal fun detachOnReturn() = Native.detach(true)

internal inline fun <T> callback(fallback: T, block: () -> T): T = try {
    block()
} catch (failure: Throwable) {
    runCatching { vlcLogger.e { "libVLC callback failed: $failure" } }
    fallback
}
