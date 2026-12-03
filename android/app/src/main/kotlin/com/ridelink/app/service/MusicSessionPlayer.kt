package com.ridelink.app.service

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import com.ridelink.app.music.ExternalTransport
import java.util.IdentityHashMap

/**
 * The player the `MediaSession` sees, and therefore everything an **external** controller can reach:
 * the lock screen, the system media controls, a notification, a Bluetooth helmet's buttons arriving
 * as media keys, and any app holding the session token (SEC-010, ADR-022 Amendment A2).
 *
 * It wraps the one real Media3 player only so that controllers can **read** it — position, duration,
 * metadata, state. **It never forwards a mutating call to it.** Media3 1.11's `MediaSession` has no
 * `onPlay`/`onSeekTo` callbacks; it calls `Player` methods on whatever it was built with, so this class
 * is the routing point, and every mutating method of the pinned `Player` interface is overridden here
 * — `MusicSessionPlayerTest` enumerates them by reflection, so one that `ForwardingPlayer` would pass
 * straight through fails the build. There are two outcomes and no third:
 *
 * - **Routed** to [ExternalTransport] — in production `MusicCoordinator`, the same call an in-app tap
 *   makes. While synchronised it is intercepted by the sync gate and becomes a leader-ordered command
 *   on both phones (ADR-024 A14); otherwise the local queue decides. Play and Pause; `setPlayWhenReady`
 *   as Play or Pause; **Stop as Pause** (stopping one phone's player would leave the other playing and
 *   the session desynchronised); seek, and seek-to-default as a seek to 0 (Media3 runs it before Play
 *   from `ENDED`); fast-forward and rewind as a seek by the real player's own increments, computed as
 *   Media3 computes them; Next and Previous to the queue owner.
 * - **Unsupported**: a no-op. Preparing (Play from `IDLE` is routed Play — Media3 prepares only when
 *   `COMMAND_PREPARE` is offered, and it is not), speed and pitch (drift correction owns the rate,
 *   ADR-004), repeat and shuffle, player volume and mute (ADR-027's coexistence gain is written to the
 *   real player directly), device volume, audio attributes, track selection, video surfaces, playlist
 *   metadata, every media-item and queue mutation (the queue is the coordinator's; and because neither
 *   `COMMAND_SET_MEDIA_ITEM` nor `COMMAND_CHANGE_MEDIA_ITEMS` is offered, Media3 never takes its
 *   playback-resumption path — a Play with no current item is plain [play]), a seek to another media
 *   item, and `release` (the real player belongs to the composition root).
 *
 * What a controller is *offered* is [ExternalControlPolicy], applied in [isCommandAvailable],
 * [getAvailableCommands] and to every listener's `onAvailableCommandsChanged` — `ForwardingPlayer`
 * otherwise passes the real player's unfiltered set straight to the session, which advertises it.
 * `RideForegroundService` grants the same set at connection time. Offering is advertisement; the
 * overrides are the enforcement, and they hold for a controller that ignores what it was offered.
 *
 * Internal playback is unaffected: `ExoPlayerMusicPlayer` and the coexistence owner drive the real
 * player directly, never through this wrapper.
 */
@UnstableApi
@Suppress("TooManyFunctions") // One override per Player mutator is the point: none may fall through.
internal class MusicSessionPlayer(
    player: Player,
    private val transport: ExternalTransport,
) : ForwardingPlayer(player) {
    // --- Routed --------------------------------------------------------------------------------

    override fun play() {
        transport.play()
    }

    override fun pause() {
        transport.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) transport.play() else transport.pause()
    }

    override fun stop() {
        transport.pause()
    }

    override fun seekTo(positionMs: Long) {
        transport.seek(positionMs.coerceAtLeast(0))
    }

    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
    ) {
        if (mediaItemIndex == currentMediaItemIndex) seekTo(positionMs)
    }

    override fun seekToDefaultPosition() {
        transport.seek(0)
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (mediaItemIndex == currentMediaItemIndex) seekToDefaultPosition()
    }

    override fun seekForward() {
        transport.seek(ExternalControlPolicy.seekForwardTarget(currentPosition, seekForwardIncrement, duration))
    }

    override fun seekBack() {
        transport.seek(ExternalControlPolicy.seekBackTarget(currentPosition, seekBackIncrement))
    }

    override fun seekToNext() {
        transport.next()
    }

    override fun seekToNextMediaItem() {
        transport.next()
    }

    override fun seekToPrevious() {
        transport.previous()
    }

    override fun seekToPreviousMediaItem() {
        transport.previous()
    }

    // --- Offered -------------------------------------------------------------------------------

    override fun isCommandAvailable(command: Int): Boolean = ExternalControlPolicy.isAvailable(command) { super.isCommandAvailable(it) }

    override fun getAvailableCommands(): Player.Commands {
        val real = super.getAvailableCommands()
        val offered = Player.Commands.Builder()
        for (command in ExternalControlPolicy.GRANTABLE) {
            if (ExternalControlPolicy.isAvailable(command, real::contains)) offered.add(command)
        }
        return offered.build()
    }

    /**
     * The wrapper this instance installed for each listener, by identity. `ForwardingPlayer` (1.11)
     * finds a listener to remove by the **identity** of the object it was given, so removing a freshly
     * built wrapper would silently leave the original registered on the process-lifetime real player —
     * found by `MusicSessionPlayerTest`: the session's listener outlived `MediaSession.release()`.
     */
    private val offeredListeners = IdentityHashMap<Player.Listener, OfferedCommandsListener>()

    override fun addListener(listener: Player.Listener) {
        val offered = synchronized(offeredListeners) { offeredListeners.getOrPut(listener) { OfferedCommandsListener(this, listener) } }
        super.addListener(offered)
    }

    override fun removeListener(listener: Player.Listener) {
        val offered = synchronized(offeredListeners) { offeredListeners.remove(listener) } ?: return
        super.removeListener(offered)
    }

    /**
     * Rewrites the one event that carries a command set, so a listener — the session among them — is
     * told what this wrapper offers rather than what the real player can do, and forwards every other
     * event unchanged. One per listener, kept in [offeredListeners] so [removeListener] hands
     * `ForwardingPlayer` the same object [addListener] did.
     *
     * **Every `Player.Listener` method is forwarded explicitly.** They are all Java `default` methods,
     * and Kotlin's `by` delegation generates no forwarder for a Java default method — measured on this
     * class: with `by delegate` it compiled to a listener that forwarded nothing but the one override,
     * which would have left the lock screen showing a stale state for ever. `MusicSessionPlayerTest`
     * enumerates the interface by reflection and fails on any method not forwarded here.
     */
    @Suppress("TooManyFunctions", "DEPRECATION")
    private class OfferedCommandsListener(
        private val owner: MusicSessionPlayer,
        private val delegate: Player.Listener,
    ) : Player.Listener {
        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            delegate.onAvailableCommandsChanged(owner.availableCommands)
        }

        override fun onEvents(
            player: Player,
            events: Player.Events,
        ) = delegate.onEvents(player, events)

        override fun onTimelineChanged(
            timeline: Timeline,
            reason: Int,
        ) = delegate.onTimelineChanged(timeline, reason)

        override fun onMediaItemTransition(
            mediaItem: MediaItem?,
            reason: Int,
        ) = delegate.onMediaItemTransition(mediaItem, reason)

        override fun onTracksChanged(tracks: Tracks) = delegate.onTracksChanged(tracks)

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = delegate.onMediaMetadataChanged(mediaMetadata)

        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = delegate.onPlaylistMetadataChanged(mediaMetadata)

        override fun onIsLoadingChanged(isLoading: Boolean) = delegate.onIsLoadingChanged(isLoading)

        @Deprecated("Deprecated in Media3")
        override fun onLoadingChanged(isLoading: Boolean) = delegate.onLoadingChanged(isLoading)

        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) =
            delegate.onTrackSelectionParametersChanged(parameters)

        @Deprecated("Deprecated in Media3")
        override fun onPlayerStateChanged(
            playWhenReady: Boolean,
            playbackState: Int,
        ) = delegate.onPlayerStateChanged(playWhenReady, playbackState)

        override fun onPlaybackStateChanged(playbackState: Int) = delegate.onPlaybackStateChanged(playbackState)

        override fun onPlayWhenReadyChanged(
            playWhenReady: Boolean,
            reason: Int,
        ) = delegate.onPlayWhenReadyChanged(playWhenReady, reason)

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) =
            delegate.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)

        override fun onIsPlayingChanged(isPlaying: Boolean) = delegate.onIsPlayingChanged(isPlaying)

        override fun onRepeatModeChanged(repeatMode: Int) = delegate.onRepeatModeChanged(repeatMode)

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = delegate.onShuffleModeEnabledChanged(shuffleModeEnabled)

        override fun onPlayerError(error: PlaybackException) = delegate.onPlayerError(error)

        override fun onPlayerErrorChanged(error: PlaybackException?) = delegate.onPlayerErrorChanged(error)

        @Deprecated("Deprecated in Media3")
        override fun onPositionDiscontinuity(reason: Int) = delegate.onPositionDiscontinuity(reason)

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) = delegate.onPositionDiscontinuity(oldPosition, newPosition, reason)

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) =
            delegate.onPlaybackParametersChanged(playbackParameters)

        override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) = delegate.onSeekBackIncrementChanged(seekBackIncrementMs)

        override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) =
            delegate.onSeekForwardIncrementChanged(seekForwardIncrementMs)

        override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) =
            delegate.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)

        override fun onAudioSessionIdChanged(audioSessionId: Int) = delegate.onAudioSessionIdChanged(audioSessionId)

        override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) = delegate.onAudioAttributesChanged(audioAttributes)

        override fun onVolumeChanged(volume: Float) = delegate.onVolumeChanged(volume)

        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = delegate.onSkipSilenceEnabledChanged(skipSilenceEnabled)

        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) = delegate.onDeviceInfoChanged(deviceInfo)

        override fun onDeviceVolumeChanged(
            volume: Int,
            muted: Boolean,
        ) = delegate.onDeviceVolumeChanged(volume, muted)

        override fun onVideoSizeChanged(videoSize: VideoSize) = delegate.onVideoSizeChanged(videoSize)

        override fun onSurfaceSizeChanged(
            width: Int,
            height: Int,
        ) = delegate.onSurfaceSizeChanged(width, height)

        override fun onRenderedFirstFrame() = delegate.onRenderedFirstFrame()

        @Deprecated("Deprecated in Media3")
        override fun onCues(cues: List<Cue>) = delegate.onCues(cues)

        override fun onCues(cueGroup: CueGroup) = delegate.onCues(cueGroup)

        override fun onMetadata(metadata: Metadata) = delegate.onMetadata(metadata)
    }

    // --- Unsupported: never offered, and a no-op for a controller that asks anyway -------------

    override fun prepare() = Unit

    override fun release() = Unit

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit

    override fun setPlaybackSpeed(speed: Float) = Unit

    override fun setRepeatMode(repeatMode: Int) = Unit

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) = Unit

    override fun setVolume(volume: Float) = Unit

    override fun mute() = Unit

    override fun unmute() = Unit

    @Deprecated("Deprecated in Media3")
    override fun setDeviceVolume(volume: Int) = Unit

    override fun setDeviceVolume(
        volume: Int,
        flags: Int,
    ) = Unit

    @Deprecated("Deprecated in Media3")
    override fun increaseDeviceVolume() = Unit

    override fun increaseDeviceVolume(flags: Int) = Unit

    @Deprecated("Deprecated in Media3")
    override fun decreaseDeviceVolume() = Unit

    override fun decreaseDeviceVolume(flags: Int) = Unit

    @Deprecated("Deprecated in Media3")
    override fun setDeviceMuted(muted: Boolean) = Unit

    override fun setDeviceMuted(
        muted: Boolean,
        flags: Int,
    ) = Unit

    override fun setAudioAttributes(
        audioAttributes: AudioAttributes,
        handleAudioFocus: Boolean,
    ) = Unit

    override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) = Unit

    override fun setPlaylistMetadata(mediaMetadata: MediaMetadata) = Unit

    override fun setMediaItems(mediaItems: List<MediaItem>) = Unit

    override fun setMediaItems(
        mediaItems: List<MediaItem>,
        resetPosition: Boolean,
    ) = Unit

    override fun setMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) = Unit

    override fun setMediaItem(mediaItem: MediaItem) = Unit

    override fun setMediaItem(
        mediaItem: MediaItem,
        startPositionMs: Long,
    ) = Unit

    override fun setMediaItem(
        mediaItem: MediaItem,
        resetPosition: Boolean,
    ) = Unit

    override fun addMediaItem(mediaItem: MediaItem) = Unit

    override fun addMediaItem(
        index: Int,
        mediaItem: MediaItem,
    ) = Unit

    override fun addMediaItems(mediaItems: List<MediaItem>) = Unit

    override fun addMediaItems(
        index: Int,
        mediaItems: List<MediaItem>,
    ) = Unit

    override fun moveMediaItem(
        currentIndex: Int,
        newIndex: Int,
    ) = Unit

    override fun moveMediaItems(
        fromIndex: Int,
        toIndex: Int,
        newIndex: Int,
    ) = Unit

    override fun replaceMediaItem(
        index: Int,
        mediaItem: MediaItem,
    ) = Unit

    override fun replaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>,
    ) = Unit

    override fun removeMediaItem(index: Int) = Unit

    override fun removeMediaItems(
        fromIndex: Int,
        toIndex: Int,
    ) = Unit

    override fun clearMediaItems() = Unit

    override fun clearVideoSurface() = Unit

    override fun clearVideoSurface(surface: Surface?) = Unit

    override fun setVideoSurface(surface: Surface?) = Unit

    override fun setVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) = Unit

    override fun clearVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) = Unit

    override fun setVideoSurfaceView(surfaceView: SurfaceView?) = Unit

    override fun clearVideoSurfaceView(surfaceView: SurfaceView?) = Unit

    override fun setVideoTextureView(textureView: TextureView?) = Unit

    override fun clearVideoTextureView(textureView: TextureView?) = Unit
}
