@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.android.purebilibili.feature.video

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.android.purebilibili.EXTRA_PENDING_NAVIGATION_ROUTE
import com.android.purebilibili.MainActivity
import com.android.purebilibili.core.store.SettingsManager
import com.android.purebilibili.feature.agreement.UserAgreementStore
import com.android.purebilibili.feature.onboarding.FirstLaunchSetupStore
import com.android.purebilibili.feature.video.playback.session.PlaybackFirstFrameTracker
import com.android.purebilibili.navigation.ScreenRoutes
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.android.purebilibili.core.lifecycle.BackgroundManager
import com.android.purebilibili.feature.video.player.PlayerBackgroundPlaybackSessions
import com.android.purebilibili.feature.video.player.MiniPlayerManager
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
        val options = InstrumentationRegistry.getArguments()
        val online = options.getString("source") == "online"
        val bvid = if (online) "BV1Q541167Qg" else "BV1E2ETest01"
        val taskId = "BV1E2ETest01_1_16"
        UserAgreementStore.accept(context)
        FirstLaunchSetupStore.markCompleted(context)
        runBlocking {
            SettingsManager.setMiniPlayerMode(context, SettingsManager.MiniPlayerMode.OFF)
            SettingsManager.setStopPlaybackOnExit(context, false)
            SettingsManager.setBackgroundPlaybackEnabled(context, true)
        }
        val frames = AtomicInteger()
        val intent = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        if (online) {
            intent.action = Intent.ACTION_VIEW
            intent.data = android.net.Uri.parse("https://www.bilibili.com/video/$bvid")
        } else {
            intent.putExtra(EXTRA_PENDING_NAVIGATION_ROUTE, ScreenRoutes.OfflineVideoPlayer.createRoute(taskId))
        }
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
            manager = onMain { MiniPlayerManager.getInstance(context) }
            await("production page owns $bvid", 90_000) {
                val active = manager.player
                if (active == null || manager.currentBvid != bvid || active.currentMediaItem == null) return@await false
                player = active
                true
            }
            inst.runOnMainSync {
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frames.incrementAndGet() }
                })
            }
            await("foreground real A/V and rendered first frame") {
                PlaybackFirstFrameTracker.observe(player).value && renderedAudioBuffers() > 0 &&
                    player.isPlaying && selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
            }
            val originalOffload = onMain { player.trackSelectionParameters.audioOffloadPreferences }
            ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME"))
                .use { it.readBytes() }
            await("Home reached background") { BackgroundManager.isInBackground }
            var previous = onMain { renderedAudioBuffers() }
            var stalledSamples = 0
            var audioLost = false
            var routingMismatch = false
            repeat(12) { index ->
                SystemClock.sleep(5_000)
                onMain {
                    val now = renderedAudioBuffers()
                    val seconds = (index + 1) * 5
                    Log.i("BiliPaiEmulatorE2E", "sample=${seconds}s buffers=$previous->$now " + snapshot())
                    if (now <= previous) stalledSamples++
                    previous = now
                    if (!BackgroundManager.isInBackground || !player.isPlaying || !selected(C.TRACK_TYPE_AUDIO) ||
                        player.playerError != null) audioLost = true
                    if (seconds >= 25 && (selected(C.TRACK_TYPE_VIDEO) ||
                        C.TRACK_TYPE_VIDEO !in player.trackSelectionParameters.disabledTrackTypes ||
                        player.trackSelectionParameters.audioOffloadPreferences != originalOffload)) routingMismatch = true
                }
            }
            val framesBeforeReturn = frames.get()
            context.startActivity(Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            })
            await("returned to foreground with A/V") {
                frames.get() > framesBeforeReturn && !BackgroundManager.isInBackground && player.isPlaying &&
                    selected(C.TRACK_TYPE_AUDIO) && selected(C.TRACK_TYPE_VIDEO)
            }
            assertTrue("Background audio lost or output stalled in $stalledSamples samples", !audioLost && stalledSamples == 0)
            if (options.getString("candidate") == "true") {
                assertTrue("Candidate changed audio preferences or left video enabled after 25s", !routingMismatch)
            }
        } finally {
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
                Log.i("BiliPaiEmulatorE2E", "$label passed: " + onMain { snapshot() })
                return
            }
            SystemClock.sleep(250)
        }
        throw AssertionError("Timed out: $label; " + onMain { snapshot() })
    }

    private fun snapshot(): String {
        if (!::player.isInitialized) return "manager active=${manager.isActive} bvid=${manager.currentBvid}"
        val params = player.trackSelectionParameters
        return "state=${player.playbackState} isPlaying=${player.isPlaying} playWhenReady=${player.playWhenReady} " +
            "suppression=${player.playbackSuppressionReason} position=${player.currentPosition} error=${player.playerError?.errorCodeName} " +
            "background=${BackgroundManager.isInBackground} keepAudio=${manager.shouldContinueBackgroundAudio()} " +
            "offloadMode=${params.audioOffloadPreferences.audioOffloadMode} sleepingForOffload=${player.isSleepingForOffload} " +
            "mode=${manager.getCurrentMode()} active=${manager.isActive} leaving=${manager.isLeavingByNavigation} " +
            "samePlayer=${manager.player === player} pip=${manager.shouldKeepPlaybackForPipTransition()} " +
            "defaultAudio=${SettingsManager.getBackgroundPlaybackEnabledSync(context)} " +
            "stopOnExit=${SettingsManager.getStopPlaybackOnExitSync(context)} " +
            "effectiveAudio=${PlayerBackgroundPlaybackSessions.effective(player, "video:${manager.currentBvid}", SettingsManager.getBackgroundPlaybackEnabledSync(context))} " +
            "disabled=${params.disabledTrackTypes} audio=${selected(C.TRACK_TYPE_AUDIO)} video=${selected(C.TRACK_TYPE_VIDEO)} " +
            "audioBuffers=${renderedAudioBuffers()}"
    }
}
