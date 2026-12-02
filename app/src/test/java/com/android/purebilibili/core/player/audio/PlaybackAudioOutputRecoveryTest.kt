@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.android.purebilibili.core.player.audio

import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackAudioOutputRecoveryTest {
    @Test
    fun vivoAndroid16AudioOnlyUsesPcm() {
        val preset = PlayerAudioEffectPreset.OFF
        val affectedApi = Build.VERSION_CODES.BAKLAVA

        assertFalse(shouldEnableBackgroundAudioOffload(1f, preset, 1f, manufacturer = "VIVO", sdkInt = affectedApi))
        assertTrue(shouldEnableBackgroundAudioOffload(1f, preset, 1f, manufacturer = "vivo", sdkInt = affectedApi - 1))
        assertTrue(shouldEnableBackgroundAudioOffload(1f, preset, 1f, manufacturer = "Google", sdkInt = affectedApi))
    }

    @Test
    fun aDeadOutputRetriesTheSameItemAndDisablesOffloadForThePlayer() {
        val recovery = PlaybackAudioOutputRecovery()
        val playback = FailedPlayback()
        val item = playback.item
        val otherPlayer = FailedPlayback().player

        assertTrue(recovery.retry(playback.player, playback.error))
        assertFalse(recovery.allowsOffload(playback.player))
        assertTrue(recovery.allowsOffload(otherPlayer))
        assertEquals(1, playback.prepares)
        assertSame(item, playback.item)
        assertEquals(14_000L, playback.position)
        assertTrue(C.TRACK_TYPE_VIDEO in playback.parameters.disabledTrackTypes)
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
            playback.parameters.audioOffloadPreferences.audioOffloadMode,
        )
    }

    @Test
    fun repeatedFailureWithoutProgressDoesNotLoopButLaterFailureCanRecover() {
        val recovery = PlaybackAudioOutputRecovery()
        val playback = FailedPlayback()

        assertTrue(recovery.retry(playback.player, playback.error))
        playback.error = audioWriteFailure()
        assertFalse(recovery.retry(playback.player, playback.error))
        playback.position += 15_000L
        assertTrue(recovery.retry(playback.player, playback.error))
        assertEquals(2, playback.prepares)
    }

    @Test
    fun doesNotResumePausedPlaybackOrRetryAStaleError() {
        val recovery = PlaybackAudioOutputRecovery()
        val playback = FailedPlayback()

        assertFalse(recovery.retry(playback.player, audioWriteFailure()))
        playback.playWhenReady = false
        assertFalse(recovery.retry(playback.player, playback.error))
        playback.playWhenReady = true
        playback.state = Player.STATE_BUFFERING
        assertFalse(recovery.retry(playback.player, playback.error))
        assertEquals(0, playback.prepares)
    }

    private class FailedPlayback {
        val item: MediaItem = MediaItem.Builder().setMediaId("listen-video").build()
        var error = audioWriteFailure()
        var state = Player.STATE_IDLE
        var playWhenReady = true
        var position = 14_000L
        var prepares = 0
        var parameters = TrackSelectionParameters.Builder()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setBackgroundAudioOffload(true)
            .build()
        val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getCurrentMediaItem" -> item
                "getPlayerError" -> error
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
                "getCurrentPosition" -> position
                "getTrackSelectionParameters" -> parameters
                "setTrackSelectionParameters" -> {
                    parameters = args[0] as TrackSelectionParameters
                    null
                }
                "prepare" -> {
                    prepares++
                    null
                }
                else -> kotlin.error("Unexpected player call: ${method.name}")
            }
        } as Player
    }

    private companion object {
        fun audioWriteFailure() =
            PlaybackException(null, null, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
    }
}
