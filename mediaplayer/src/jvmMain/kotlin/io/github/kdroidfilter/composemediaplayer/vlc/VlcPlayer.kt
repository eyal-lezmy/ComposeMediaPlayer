package io.github.kdroidfilter.composemediaplayer.vlc

import com.sun.jna.Native
import com.sun.jna.Pointer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal data class TrackDescription(val id: Int, val description: String?)

/** The command queue is also the lifetime boundary for every native player handle. */
internal class VlcPlayer(
    private val factory: VlcFactory,
    private val video: VlcVideoOutput,
    private val events: (Int, Long, Float) -> Unit,
    private val audio: LibVlc.Audio? = null,
) {
    private val api = factory.api
    private val commands = Executors.newSingleThreadExecutor { task ->
        Thread(task, "libVLC commands").apply { isDaemon = true }
    }
    private lateinit var player: Pointer
    private lateinit var manager: Pointer
    @Volatile private var generation = 0L

    private val event = LibVlc.Event { pointer, _ ->
        callback(Unit) {
            // libvlc_event_t = int type, aligned void *object, union u. Copy only the active
            // member before returning. Never re-enter playback from a native callback.
            val type = pointer.getInt(0)
            val payload = Native.POINTER_SIZE * 2L
            val ms = if (type == LibVlc.TIME || type == LibVlc.LENGTH) pointer.getLong(payload) else 0L
            val cache = if (type == LibVlc.BUFFERING) pointer.getFloat(payload) else 0f
            val source = generation
            submit { if (source == generation) events(type, ms, cache) }
        }
    }

    init {
        try {
            commands.submit {
                player = checkNotNull(api.libvlc_media_player_new(factory.instance)) { "libvlc_media_player_new failed" }
                try {
                    manager = api.libvlc_media_player_event_manager(player)
                    video.install(api, player)
                    if (audio != null) {
                        api.libvlc_audio_set_callbacks(player, audio, null, null, null, null, null)
                        api.libvlc_audio_set_format(player, "S16N", 48000, 2)
                    }
                    for (type in TYPES) check(api.libvlc_event_attach(manager, type, event, null) == 0)
                    active.add(this)
                } catch (failure: Throwable) {
                    api.libvlc_media_player_release(player)
                    throw failure
                }
            }.get()
        } catch (failure: Throwable) {
            commands.shutdown()
            throw failure
        }
    }

    @Synchronized fun submit(block: VlcPlayer.() -> Unit) {
        if (!commands.isShutdown) commands.execute {
            try {
                block()
            } catch (failure: Throwable) {
                vlcLogger.e { "libVLC command failed: $failure" }
                events(LibVlc.ERROR, 0, 0f)
            }
        }
    }

    /** Blocking reads for off-UI diagnostics and tests only. */
    @Synchronized fun <T> query(block: VlcPlayer.() -> T): Future<T> =
        commands.submit<T> { block() }

    // Only the command thread calls the following functions.
    fun open(uri: String, options: Array<String> = emptyArray()): Boolean {
        if (generation != 0L) stop()
        generation++
        val media = if (MRL.containsMatchIn(uri)) api.libvlc_media_new_location(factory.instance, uri)
        else api.libvlc_media_new_path(factory.instance, uri)
        if (media == null) return false
        try {
            for (option in options) api.libvlc_media_add_option(media, option)
            api.libvlc_media_player_set_media(player, media)
        } finally {
            api.libvlc_media_release(media)
        }
        return play()
    }

    fun play() = api.libvlc_media_player_play(player) == 0
    fun pause(paused: Boolean) = api.libvlc_media_player_set_pause(player, if (paused) 1 else 0)
    fun stop() = api.libvlc_media_player_stop(player)
    fun rate(value: Float) = api.libvlc_media_player_set_rate(player, value)
    fun position() = api.libvlc_media_player_get_position(player)
    fun seek(value: Float) = api.libvlc_media_player_set_position(player, value)
    fun seekable() = api.libvlc_media_player_is_seekable(player) != 0
    fun time() = api.libvlc_media_player_get_time(player)
    fun setTime(ms: Long) = api.libvlc_media_player_set_time(player, ms)
    fun length() = api.libvlc_media_player_get_length(player)
    fun volume() = api.libvlc_audio_get_volume(player)
    fun setVolume(percent: Int) = api.libvlc_audio_set_volume(player, percent)
    fun audioId() = api.libvlc_audio_get_track(player)
    fun subtitleId() = api.libvlc_video_get_spu(player)
    fun selectAudio(id: Int) = api.libvlc_audio_set_track(player, id)
    fun selectSubtitle(id: Int) = api.libvlc_video_set_spu(player, id)
    fun audioTracks() = tracks(api.libvlc_audio_get_track_description(player))
    fun subtitles() = tracks(api.libvlc_video_get_spu_description(player))

    private fun tracks(head: Pointer?): List<TrackDescription> {
        if (head == null) return emptyList()
        try {
            return buildList {
                var node: Pointer? = head
                while (node != null) {
                    val track = LibVlc.Track(node)
                    if (track.id >= 0) add(TrackDescription(track.id, track.name?.getString(0, "UTF-8")))
                    node = track.next
                }
            }
        } finally {
            api.libvlc_track_description_list_release(head)
        }
    }

    fun statistics(): LibVlc.Stats? {
        val media = api.libvlc_media_player_get_media(player) ?: return null
        return try {
            LibVlc.Stats().takeIf { api.libvlc_media_get_stats(media, it) != 0 }
        } finally {
            api.libvlc_media_release(media)
        }
    }

    @Synchronized fun release() {
        if (commands.isShutdown) return
        commands.execute {
            for (type in TYPES) api.libvlc_event_detach(manager, type, event, null)
            stop()
            api.libvlc_media_player_release(player)
            active.remove(this)
        }
        commands.shutdown()
    }

    fun awaitRelease() = check(commands.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS))

    private companion object {
        // JNA callback pointers are weak. Root the whole graph until stop/cleanup and release return.
        val active = ConcurrentHashMap.newKeySet<VlcPlayer>()
        val MRL = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*://|file:/)")
        val TYPES = intArrayOf(
            LibVlc.BUFFERING, LibVlc.PLAYING, LibVlc.PAUSED, LibVlc.STOPPED, LibVlc.END,
            LibVlc.ERROR, LibVlc.TIME, LibVlc.LENGTH, LibVlc.ES_ADDED, LibVlc.ES_DELETED, LibVlc.ES_SELECTED,
        )
    }
}
