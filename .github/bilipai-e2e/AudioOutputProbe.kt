@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.android.purebilibili.core.player

import android.util.Log
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink

internal object AudioOutputProbe : AnalyticsListener {
    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        Log.i("BiliPaiAudioProbe", "AudioTrack init offload=${audioTrackConfig.offload} encoding=${audioTrackConfig.encoding} sampleRate=${audioTrackConfig.sampleRate}")
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        val code = (audioSinkError as? AudioSink.WriteException)?.errorCode
        Log.i("BiliPaiAudioProbe", "AudioSink error=${audioSinkError.javaClass.simpleName} writeCode=$code position=${eventTime.currentPlaybackPositionMs}")
    }
}
