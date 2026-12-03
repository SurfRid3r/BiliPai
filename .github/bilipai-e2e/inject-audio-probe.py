"""Add the same read-only hooks to a disposable debug build checkout."""
from pathlib import Path
import shutil
import sys

sources = Path("app/src/main/java/com/android/purebilibili")
probe = "com.android.purebilibili.core.player.AudioOutputProbe"


def replace(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f"Expected exactly one injection point: {old}")
    return text.replace(old, new)


def edit(path, old, new):
    file = sources / path
    file.write_text(replace(file.read_text(), old, new))


debug = Path("app/src/debug/java/com/android/purebilibili/core/player")
debug.mkdir(parents=True, exist_ok=True)
shutil.copyfile(sys.argv[1], debug / "AudioOutputProbe.kt")

edit(
    "core/player/AppVideoDecoderPreference.kt",
    "VideoDecoderDiagnostics.attach(this, PlayerSettingsCache.isHwDecodeEnabled(context))",
    "AudioOutputProbe.attach(VideoDecoderDiagnostics.attach(this, PlayerSettingsCache.isHwDecodeEnabled(context)), context)",
)
edit(
    "feature/video/state/VideoDetailPlayerFactory.kt",
    ".let { VideoDecoderDiagnostics.attach(it, preferHardware) }",
    f".let {{ {probe}.attach(VideoDecoderDiagnostics.attach(it, preferHardware), context) }}",
)
edit("core/lifecycle/BackgroundManager.kt", "        notifyListeners(false)",
     f'        {probe}.lifecycle(null, "app_foreground")\n        notifyListeners(false)')
edit("core/lifecycle/BackgroundManager.kt", "        notifyListeners(true)",
     f'        {probe}.lifecycle(null, "app_background")\n        notifyListeners(true)')

manager = sources / "feature/video/player/MiniPlayerManager.kt"
text = manager.read_text()
start = text.index("    override fun onEnterBackground()")
end = text.index("    private fun applyIdlePlaybackRelease", start)
body = text[start:end]
for entry, stage in (
    ("    override fun onEnterBackground() {", "background"),
    ("    override fun onEnterForeground() {", "foreground"),
):
    body = replace(body, entry, entry + f'\n        {probe}.lifecycle(player, "{stage}_entry", "remote=${{remoteAudio.active}} live=$isLiveMode active=$isActive lowMemory=$isLowMemoryMode")')
body = replace(body, "        if (shouldPauseOnBackground) {",
               f'        {probe}.lifecycle(currentPlayer, "background_policy", "keepAudio=$shouldKeepBackgroundAudio pause=$shouldPauseOnBackground disableVideo=$shouldDisableVideoTrack mode=${{getCurrentMode().name}} pip=${{shouldKeepPlaybackForPipTransition()}} leaving=$isLeavingByNavigation")\n        if (shouldPauseOnBackground) {{')
for marker, stage in (
    ('            Logger.d(TAG, "🔋 后台纯音频', "background_detached"),
    ('            Logger.d(TAG, "🔋 后台即时优化', "background_idle"),
    ('            Logger.d(TAG, "🔋 后台 AV1', "background_av1"),
    ('        scheduleBackgroundVideoOptimization(currentPlayer)', "background_delay"),
    ('            Logger.d(TAG, "🔋 内存压力(level=$level)：升级', "background_trim_idle"),
    ('                Logger.d(TAG, "🔋 内存压力(level=$level)：提前', "background_trim"),
    ('            applyHeavyBackgroundVideoOptimization(\n                currentPlayer = activePlayer,', "background_timer"),
    ('        currentPlayer.trackSelectionParameters = resolveTrackSelectionParametersForBackground(', "background_tracks_before"),
    ('        if (shouldClearVideoSurfaceOnEnterBackground(shouldDisableVideoTrack = true))', "background_tracks_after"),
    ('            currentPlayer.trackSelectionParameters = originalParams', "foreground_tracks_before"),
    ('            savedTrackParams = null\n            Logger.d(TAG, "🌅 前台模式', "foreground_tracks_after"),
    ('            currentPlayer.seekTo(restorePositionMs)', "foreground_seek"),
    ('            currentPlayer.prepare()', "foreground_prepare"),
):
    indent = marker[:len(marker) - len(marker.lstrip())]
    player = "activePlayer" if stage in {"background_trim", "background_trim_idle", "background_timer"} else "currentPlayer"
    body = replace(body, marker, indent + f'{probe}.lifecycle({player}, "{stage}")\n' + marker)
manager.write_text(text[:start] + body + text[end:])
