package io.github.kdroidfilter.composemediaplayer.vlc

import io.github.kdroidfilter.composemediaplayer.VideoPlayerError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class VlcKitVideoPlayerStateTest {

    @Test
    fun trackLanguageIsTheBracketedPartOfTheDescription() {
        assertEquals("English", vlcTrackLanguage("Track 1 - [English]"))
        assertEquals("French", vlcTrackLanguage(" French "))
        assertEquals("]odd[", vlcTrackLanguage("]odd["))
    }

    @Test
    fun anUnusableUrlIsReportedAsAnError() {
        val state = VlcKitVideoPlayerState()
        state.openUri("")
        assertIs<VideoPlayerError.SourceError>(state.error)
        assertFalse(state.isLoading)
        state.dispose()
    }

    @Test
    fun settingsAreKeptWithinTheirRange() {
        val state = VlcKitVideoPlayerState()
        state.volume = 3f
        state.playbackSpeed = 9f
        assertEquals(1f, state.volume)
        assertEquals(2f, state.playbackSpeed)
        state.dispose()
        state.dispose()
    }
}
