package com.android.purebilibili.feature.video.state

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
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

internal typealias PlayerErrorRecoveryAction = com.android.purebilibili.core.player.PlayerErrorRecoveryAction
internal fun decidePlayerErrorRecovery(errorCode: Int, hasCdnAlternatives: Boolean, retryCount: Int, maxRetries: Int,
    cdnSwitchCount: Int, maxCdnSwitches: Int, isDecoderLikeFailure: Boolean, isPremiumAudioFailure: Boolean = false) =
    com.android.purebilibili.core.player.decidePlayerErrorRecovery(errorCode, hasCdnAlternatives, retryCount, maxRetries,
        cdnSwitchCount, maxCdnSwitches, isDecoderLikeFailure, isPremiumAudioFailure)
internal fun isNetworkPlaybackError(errorCode: Int) = com.android.purebilibili.core.player.isNetworkPlaybackError(errorCode)
internal fun isDecoderLikeFailure(errorMessage: String?, causeClassName: String?, errorCode: Int = 0) =
    com.android.purebilibili.core.player.isDecoderLikeFailure(errorMessage, causeClassName, errorCode)
