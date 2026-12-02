package com.android.purebilibili.feature.video.state

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException
import com.android.purebilibili.core.player.audio.isLocalPlaybackOutputFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerErrorRecoveryPolicyTest {

    @Test
    fun audioTrackErrorsUseLocalRecovery() {
        for (errorCode in listOf(
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
        )) {
            assertTrue(isLocalPlaybackOutputFailure(PlaybackException(null, null, errorCode)))
        }
    }

    @Test
    fun localRecoveryDistinguishesActivePlaybackStallFromBufferingAndConnectionTimeouts() {
        val stuckPlaying = PlaybackException(
            null,
            StuckPlayerException(StuckPlayerException.STUCK_PLAYING_NO_PROGRESS, 10_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        val stuckBuffering = PlaybackException(
            null,
            StuckPlayerException(StuckPlayerException.STUCK_BUFFERING_NO_PROGRESS, 10_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )

        assertTrue(isLocalPlaybackOutputFailure(stuckPlaying))
        assertFalse(isLocalPlaybackOutputFailure(stuckBuffering))
        assertFalse(isLocalPlaybackOutputFailure(PlaybackException(null, null, PlaybackException.ERROR_CODE_TIMEOUT)))
        assertFalse(isLocalPlaybackOutputFailure(
            PlaybackException(null, null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        ))
    }

    @Test
    fun networkErrorPrefersCdnSwitchWhenAlternativesExist() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            hasCdnAlternatives = true,
            retryCount = 0,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = false
        )

        assertEquals(PlayerErrorRecoveryAction.SWITCH_CDN, action)
    }

    @Test
    fun networkErrorRetriesWhenNoCdnAlternatives() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            hasCdnAlternatives = false,
            retryCount = 0,
            maxRetries = 3,
            cdnSwitchCount = 2,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = false
        )

        assertEquals(PlayerErrorRecoveryAction.RETRY_NETWORK, action)
    }

    @Test
    fun decoderLikeFailureFallsBackToSafeCodecFirst() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            hasCdnAlternatives = false,
            retryCount = 0,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = true
        )

        assertEquals(PlayerErrorRecoveryAction.RETRY_DECODER_FALLBACK, action)
    }

    @Test
    fun premiumAudioFailureBypassesGenericRetryLoop() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            hasCdnAlternatives = true,
            retryCount = 0,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = false,
            isPremiumAudioFailure = true
        )

        assertEquals(PlayerErrorRecoveryAction.FALLBACK_PREMIUM_AUDIO, action)
    }

    @Test
    fun decoderLikeFailureAllowsSecondaryThenAvcFallback() {
        val secondFallback = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            hasCdnAlternatives = false,
            retryCount = 1,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = true
        )
        val exhausted = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            hasCdnAlternatives = false,
            retryCount = 2,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = true
        )

        assertEquals(PlayerErrorRecoveryAction.RETRY_DECODER_FALLBACK, secondFallback)
        assertEquals(PlayerErrorRecoveryAction.GIVE_UP, exhausted)
    }

    @Test
    fun nonNetworkNonDecoderRetriesOnce() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            hasCdnAlternatives = false,
            retryCount = 0,
            maxRetries = 3,
            cdnSwitchCount = 0,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = false
        )

        assertEquals(PlayerErrorRecoveryAction.RETRY_NON_NETWORK, action)
    }

    @Test
    fun givesUpWhenRetryBudgetExhausted() {
        val action = decidePlayerErrorRecovery(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            hasCdnAlternatives = false,
            retryCount = 3,
            maxRetries = 3,
            cdnSwitchCount = 2,
            maxCdnSwitches = 2,
            isDecoderLikeFailure = false
        )

        assertEquals(PlayerErrorRecoveryAction.GIVE_UP, action)
    }

    @Test
    fun detectsDecoderLikeFailureFromMessageAndCauseHints() {
        val fromMessage = isDecoderLikeFailure(
            errorMessage = "Decoder init failed: OMX.qcom.video.decoder.hevc",
            causeClassName = null
        )
        val fromCause = isDecoderLikeFailure(
            errorMessage = null,
            causeClassName = "androidx.media3.exoplayer.mediacodec.MediaCodecRenderer\$DecoderInitializationException"
        )

        assertEquals(true, fromMessage)
        assertEquals(true, fromCause)
    }
}
