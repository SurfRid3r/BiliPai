@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.android.purebilibili.feature.video

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.android.purebilibili.core.lifecycle.BackgroundManager
import com.android.purebilibili.feature.video.player.MiniPlayerManager
import com.android.purebilibili.feature.video.player.PlayerBackgroundPlaybackSessions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackgroundAudioLifecycleEmulatorTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private lateinit var player: ExoPlayer
    private lateinit var manager: MiniPlayerManager

    @Test
    fun homePreservesAudioAndReturnRestoresVideo() {
        val audioStarted = AtomicBoolean()
        val intent = Intent(context, PlayerParityTestActivity::class.java)
        val scenario = ActivityScenario.launch<PlayerParityTestActivity>(intent)
        try {
            scenario.onActivity { activity ->
                player = activity.player
                manager = MiniPlayerManager.getInstance(context)
                val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
                player.setMediaSource(MergingMediaSource(
                    source.createMediaSource(MediaItem.fromUri("asset:///player_speed_video.mp4")),
                    source.createMediaSource(MediaItem.fromUri("asset:///player_speed_hires.flac")),
                ))
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                        audioStarted.set(true)
                    }
                })
                manager.beginPageOwnedPlayback(player, useManagedQueue = false)
                manager.updatePagePlaybackMetadata(player, "fixture", 1L, 1L, "Local A/V fixture", "", "")
                PlayerBackgroundPlaybackSessions.forContent(player, "video:fixture").select(true)
                player.prepare()
                player.play()
            }
            await("foreground real A/V") {
                audioStarted.get() && player.isPlaying && selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
            }
            val originalOffload = onMain { player.trackSelectionParameters.audioOffloadPreferences }
            ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME"))
                .use { it.readBytes() }
            await("background drops video but preserves audio routing", 60_000) {
                BackgroundManager.isInBackground && player.isPlaying &&
                    selected(C.TRACK_TYPE_AUDIO) && !selected(C.TRACK_TYPE_VIDEO) &&
                    C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes &&
                    player.trackSelectionParameters.audioOffloadPreferences == originalOffload
            }
            var previous = onMain { renderedAudioBuffers() }
            repeat(3) { sample ->
                SystemClock.sleep(10_000)
                val now = onMain {
                    assertTrue("background audio state lost", BackgroundManager.isInBackground &&
                        player.isPlaying && player.playerError == null && selected(C.TRACK_TYPE_AUDIO))
                    renderedAudioBuffers()
                }
                assertTrue("audio decoder output did not advance: $previous -> $now", now > previous)
                Log.i("BiliPaiEmulatorE2E", "background ${(sample + 1) * 10}s: audio buffers $previous -> $now")
                previous = now
            }
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            await("returned to foreground with A/V") {
                !BackgroundManager.isInBackground && player.isPlaying &&
                    selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
            }
        } finally {
            inst.runOnMainSync { if (::manager.isInitialized && ::player.isInitialized) manager.endPageOwnedPlayback(player) }
            scenario.close()
        }
    }

    private fun selected(type: Int) = player.currentTracks.groups.any { it.type == type && it.isSelected }

    private fun renderedAudioBuffers() = player.audioDecoderCounters?.let {
        it.ensureUpdated()
        it.renderedOutputBufferCount
    } ?: 0

    private fun <T : Any> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        inst.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun await(label: String, timeoutMs: Long = 40_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(predicate)) {
                Log.i("BiliPaiEmulatorE2E", label)
                return
            }
            SystemClock.sleep(250)
        }
        assertTrue("Timed out: $label; " + onMain {
            "state=${player.playbackState} position=${player.currentPosition} error=${player.playerError} " +
                "background=${BackgroundManager.isInBackground} audio=${selected(C.TRACK_TYPE_AUDIO)} video=${selected(C.TRACK_TYPE_VIDEO)}"
        }, false)
    }
}
