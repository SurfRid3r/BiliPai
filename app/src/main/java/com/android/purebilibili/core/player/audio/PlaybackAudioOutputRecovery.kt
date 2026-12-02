@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.android.purebilibili.core.player.audio

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.StuckPlayerException
import java.lang.ref.WeakReference
import kotlin.math.abs

internal fun isLocalPlaybackOutputFailure(error: PlaybackException): Boolean =
    when (error.errorCode) {
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED -> true
        PlaybackException.ERROR_CODE_TIMEOUT ->
            (error.cause as? StuckPlayerException)?.stuckType == StuckPlayerException.STUCK_PLAYING_NO_PROGRESS
        else -> false
    }

/** Retries an invalidated local output on the player's application thread. */
internal class PlaybackAudioOutputRecovery {
    private var lastPlayer: WeakReference<Player>? = null
    private var lastItem: MediaItem? = null
    private var lastPositionMs = 0L

    fun allowsOffload(player: Player): Boolean = lastPlayer?.get() !== player

    fun retry(player: Player, error: PlaybackException): Boolean {
        val item = player.currentMediaItem ?: return false
        if (player.playerError !== error || player.playbackState != Player.STATE_IDLE ||
            !player.playWhenReady
        ) return false

        val positionMs = player.currentPosition
        if (!allowsOffload(player) && lastItem === item &&
            abs(positionMs - lastPositionMs) < 1_000L
        ) return false

        lastPlayer = WeakReference(player)
        lastItem = item
        lastPositionMs = positionMs
        val parameters = player.trackSelectionParameters
        if (parameters.audioOffloadPreferences.audioOffloadMode !=
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
        ) {
            player.trackSelectionParameters = parameters.buildUpon()
                .setBackgroundAudioOffload(false)
                .build()
        }
        // prepare keeps the current media item, position and play intent while recreating the output.
        player.prepare()
        return true
    }
}
