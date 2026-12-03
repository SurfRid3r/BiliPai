@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.android.purebilibili.core.player

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.android.purebilibili.core.lifecycle.BackgroundManager
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.ArrayDeque

/** Debug CI only. Log typed values and exception classes, without messages or media identifiers. */
internal class AudioOutputProbe private constructor(player: ExoPlayer, context: Context) : AnalyticsListener {
    private val playerRef = WeakReference(player)
    private val playerId = id(player)
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val handler = Handler(player.applicationLooper)
    private var generation = 0
    private val outputs = ArrayDeque<Pair<Int, AudioSink.AudioTrackConfig>>()
    private var heartbeatScheduled = false
    private val heartbeat = Runnable {
        heartbeatScheduled = false
        val active = playerRef.get()
        if (active != null && observesProgress(active)) {
            log("heartbeat", state(active))
            scheduleHeartbeat()
        }
    }

    private fun scheduleHeartbeat() {
        if (heartbeatScheduled) return
        heartbeatScheduled = handler.postDelayed(heartbeat, 5_000)
    }

    private fun observesProgress(player: Player): Boolean =
        player.playWhenReady && (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)

    private fun log(event: String, details: String = "") {
        val output = outputs.peekLast()?.first ?: 0
        Log.i(TAG, "ms=${SystemClock.elapsedRealtime()} player=$playerId output=$output event=$event $details")
    }

    private fun state(player: Player): String {
        val params = player.trackSelectionParameters
        val offload = params.audioOffloadPreferences
        val buffers = (player as? ExoPlayer)?.audioDecoderCounters?.let {
            it.ensureUpdated()
            it.renderedOutputBufferCount
        }
        return "bg=${BackgroundManager.isInBackground} state=${player.playbackState} playing=${player.isPlaying} " +
            "ready=${player.playWhenReady} suppression=${player.playbackSuppressionReason} loading=${player.isLoading} " +
            "posMs=${player.currentPosition} bufferedMs=${player.bufferedPosition} audioBuffers=$buffers " +
            "audioSelected=${player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)} " +
            "videoSelected=${player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)} " +
            "videoDisabled=${C.TRACK_TYPE_VIDEO in params.disabledTrackTypes} offloadPref=${offload.audioOffloadMode} " +
            "gaplessRequired=${offload.isGaplessSupportRequired} speedChangeRequired=${offload.isSpeedChangeSupportRequired}"
    }

    override fun onEvents(player: Player, events: AnalyticsListener.Events) {
        if (events.containsAny(
                AnalyticsListener.EVENT_PLAYBACK_STATE_CHANGED,
                AnalyticsListener.EVENT_PLAY_WHEN_READY_CHANGED,
                AnalyticsListener.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                AnalyticsListener.EVENT_IS_PLAYING_CHANGED,
                AnalyticsListener.EVENT_TRACKS_CHANGED,
                AnalyticsListener.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED,
            )
        ) log("playback_state", state(player))
        if (observesProgress(player)) scheduleHeartbeat()
    }

    override fun onAudioInputFormatChanged(eventTime: EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        val mime = format.sampleMimeType?.takeIf { AUDIO_MIME.matches(it) }
        log("audio_input", "mime=$mime rate=${format.sampleRate} channels=${format.channelCount} pcmEncoding=${format.pcmEncoding} bitrate=${format.averageBitrate}")
    }

    override fun onAudioTrackInitialized(eventTime: EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        outputs.addLast(++generation to audioTrackConfig)
        val connectedOutputs = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map { it.type }?.distinct()?.sorted()
        }.getOrNull()
        log("track_init", track(audioTrackConfig) + " connectedOutputTypes=$connectedOutputs")
    }

    override fun onAudioTrackReleased(eventTime: EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        val releasedConfig = track(audioTrackConfig)
        val match = outputs.firstOrNull { track(it.second) == releasedConfig }
        if (match != null) outputs.remove(match)
        log("track_release", "releasedOutput=${match?.first} $releasedConfig")
    }

    private fun track(config: AudioSink.AudioTrackConfig): String =
        "actualOffload=${config.offload} pcm=${Util.isEncodingLinearPcm(config.encoding)} encoding=${config.encoding} " +
            "rate=${config.sampleRate} channelMask=${config.channelConfig} bufferBytes=${config.bufferSize} tunnel=${config.tunneling}"

    override fun onAudioPositionAdvancing(eventTime: EventTime, playoutStartSystemTimeMs: Long) {
        log("audio_advancing", "posMs=${eventTime.currentPlaybackPositionMs}")
    }

    override fun onRenderedFirstFrame(eventTime: EventTime, output: Any, renderTimeMs: Long) {
        log("first_frame", "posMs=${eventTime.currentPlaybackPositionMs}")
    }

    override fun onAudioUnderrun(eventTime: EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        log("audio_underrun", "bufferBytes=$bufferSize bufferMs=$bufferSizeMs lastFeedMs=$elapsedSinceLastFeedMs")
    }

    override fun onAudioSinkError(eventTime: EventTime, audioSinkError: Exception) =
        log("sink_error", "posMs=${eventTime.currentPlaybackPositionMs} causes=${causeChain(audioSinkError)}")

    override fun onAudioCodecError(eventTime: EventTime, audioCodecError: Exception) =
        log("codec_error", "posMs=${eventTime.currentPlaybackPositionMs} causes=${causeChain(audioCodecError)}")

    override fun onPlayerError(eventTime: EventTime, error: PlaybackException) =
        log("player_error", "posMs=${eventTime.currentPlaybackPositionMs} playerErrorCode=${error.errorCode} causes=${causeChain(error)}")

    override fun onLoadError(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) =
        log("load_error", "posMs=${eventTime.currentPlaybackPositionMs} dataType=${mediaLoadData.dataType} trackType=${mediaLoadData.trackType} bytes=${loadEventInfo.bytesLoaded} canceled=$wasCanceled causes=${causeChain(error)}")

    override fun onPlayerReleased(eventTime: EventTime) {
        handler.removeCallbacks(heartbeat)
        log("player_release")
    }

    private fun causeChain(error: Throwable): String =
        generateSequence(error) { it.cause }.take(8).joinToString("->") { cause ->
            val fields = when (cause) {
                is AudioSink.WriteException -> "(writeCode=${cause.errorCode},recoverable=${cause.isRecoverable})"
                is AudioSink.InitializationException -> "(trackState=${cause.audioTrackState},recoverable=${cause.isRecoverable})"
                is HttpDataSource.InvalidResponseCodeException -> "(httpStatus=${cause.responseCode},type=${cause.type})"
                is HttpDataSource.HttpDataSourceException -> "(type=${cause.type},code=${cause.reason})"
                else -> ""
            }
            cause.javaClass.simpleName + fields
        }

    companion object {
        private const val TAG = "BiliPaiAudioProbe"
        private val AUDIO_MIME = Regex("audio/[a-zA-Z0-9.+-]{1,40}")

        private fun id(player: Player?): String = player?.let { System.identityHashCode(it).toString(16) } ?: "none"

        fun attach(player: ExoPlayer, context: Context): ExoPlayer {
            player.addAnalyticsListener(AudioOutputProbe(player, context))
            return player
        }

        fun lifecycle(player: Player?, stage: String, detail: String = "") {
            val params = player?.trackSelectionParameters
            val offload = params?.audioOffloadPreferences
            val videoDisabled = params?.disabledTrackTypes?.contains(C.TRACK_TYPE_VIDEO)
            Log.i(TAG, "ms=${SystemClock.elapsedRealtime()} player=${id(player)} event=$stage " +
                "videoDisabled=$videoDisabled offloadPref=${offload?.audioOffloadMode} " +
                "gaplessRequired=${offload?.isGaplessSupportRequired} speedChangeRequired=${offload?.isSpeedChangeSupportRequired} $detail")
        }
    }
}
