@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.android.purebilibili.feature.video

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import androidx.media3.ui.PlayerView
import com.android.purebilibili.MainActivity
import java.util.concurrent.atomic.AtomicInteger
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
        val frames = AtomicInteger()
        val intent = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        context.startActivity(intent)
        val host = AtomicReference<MainActivity>()
        val deadline = SystemClock.elapsedRealtime() + 40_000
        while (host.get() == null && SystemClock.elapsedRealtime() < deadline) {
            inst.runOnMainSync {
                host.set(ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull())
            }
            SystemClock.sleep(100)
        }
        val activity = requireNotNull(host.get()) { "Launcher did not resume MainActivity" }
        try {
            inst.runOnMainSync {
                player = ExoPlayer.Builder(activity).build()
                val view = PlayerView(activity).also { it.player = player }
                activity.addContentView(view, ViewGroup.LayoutParams(640, 360))
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frames.incrementAndGet() }
                })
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
                manager.retainPlayerForPage(player)
                manager.setVideoInfo("fixture", "Local A/V fixture", "", "", 1L, 1L, player)
                PlayerBackgroundPlaybackSessions.forContent(player, "video:fixture").select(true)
                player.prepare()
                player.play()
            }
            await("foreground real A/V") {
                frames.get() > 0 && audioStarted.get() && player.isPlaying && selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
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
            val framesBeforeReturn = frames.get()
            context.startActivity(Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            })
            await("returned to foreground with A/V") {
                frames.get() > framesBeforeReturn && !BackgroundManager.isInBackground && player.isPlaying &&
                    selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
            }
        } finally {
            inst.runOnMainSync {
                if (::manager.isInitialized && ::player.isInitialized) manager.endPageOwnedPlayback(player)
                if (::player.isInitialized) player.release()
            }
            inst.runOnMainSync { activity.finish() }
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
        var nextLog = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (SystemClock.elapsedRealtime() >= nextLog) {
                Log.i("BiliPaiEmulatorE2E", "$label: " + onMain { snapshot() })
                nextLog = SystemClock.elapsedRealtime() + 2_000
            }
            if (onMain(predicate)) {
                Log.i("BiliPaiEmulatorE2E", label)
                return
            }
            SystemClock.sleep(250)
        }
        throw AssertionError("Timed out: $label; " + onMain { snapshot() })
    }

    private fun snapshot(): String {
        val params = player.trackSelectionParameters
        return "state=${player.playbackState} isPlaying=${player.isPlaying} playWhenReady=${player.playWhenReady} " +
            "suppression=${player.playbackSuppressionReason} position=${player.currentPosition} error=${player.playerError} " +
            "background=${BackgroundManager.isInBackground} keepAudio=${manager.shouldContinueBackgroundAudio()} " +
            "offloadMode=${params.audioOffloadPreferences.audioOffloadMode} sleepingForOffload=${player.isSleepingForOffload} " +
            "disabled=${params.disabledTrackTypes} audio=${selected(C.TRACK_TYPE_AUDIO)} video=${selected(C.TRACK_TYPE_VIDEO)} " +
            "audioBuffers=${renderedAudioBuffers()}"
    }
}
