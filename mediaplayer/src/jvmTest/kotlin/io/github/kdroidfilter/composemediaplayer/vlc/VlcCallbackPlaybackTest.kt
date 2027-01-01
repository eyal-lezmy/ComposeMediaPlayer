package io.github.kdroidfilter.composemediaplayer.vlc

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Plays a remote mkv end-to-end through the **bundled** libVLC and the RV32 callback surface: native load
 * (libvlccore preload + plugin path), any HTTP redirect/byte-range handling, Matroska demux, decode, and
 * RV32 frame delivery. Headless — no Compose, no GUI.
 *
 * Opt-in: set `VLC_TEST_URL` to a direct media URL. Unset → the test no-ops, so CI without a media
 * endpoint stays green.
 */
class VlcCallbackPlaybackTest {

    @Test
    fun playsRemoteMkv() {
        val url = System.getenv("VLC_TEST_URL")?.takeIf { it.isNotBlank() } ?: run {
            println("VLC_TEST_URL unset — skipping callback playback test")
            return
        }

        val frames = AtomicInteger(0)
        val playing = AtomicBoolean(false)
        val errored = AtomicBoolean(false)
        val length = AtomicLong(0)

        val player = VlcPlayer(
            VlcNativeInit.factory(),
            VlcVideoOutput(VlcSurfaceFormat.Packed) { frames.incrementAndGet() },
            { type, ms, _ ->
                when (type) {
                    LibVlc.PLAYING -> playing.set(true)
                    LibVlc.ERROR -> errored.set(true)
                    LibVlc.LENGTH -> length.set(ms)
                }
            },
        )
        player.submit {
            setVolume(0)
            if (!open(url)) errored.set(true)
        }

        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (errored.get()) break
            if (frames.get() > 5 && length.get() > 0) break
            Thread.sleep(200)
        }

        val f = frames.get(); val len = length.get()
        println("playback result: playing=${playing.get()} frames=$f length=${len}ms errored=${errored.get()}")

        player.release()
        player.awaitRelease()

        assertTrue(!errored.get(), "libVLC reported an error opening the media")
        assertTrue(playing.get(), "player never reached PLAYING")
        assertTrue(len > 0, "no media length reported")
        assertTrue(f > 5, "no video frames decoded (got $f)")
    }
}
