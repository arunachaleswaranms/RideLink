package com.ridelink.app.service

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.ridelink.app.music.ExternalTransport
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SEC-010 (ADR-022 Amendment A2): **an external media controller can reach playback only through the
 * one transport the in-app controls use, and can change nothing else.**
 *
 * [MusicSessionPlayer] wraps the real Media3 player for the `MediaSession`. Here the real player is a
 * [RealPlayerDouble] that records every call reaching it, and the transport is a recording
 * [ExternalTransport] standing in for `MusicCoordinator` (whose gate routing — leader-ordered while
 * synchronised, local otherwise — is proved against the real `SyncPlaybackCoordinator` by
 * `SyncPlaybackTransportOwnershipTest`). The assertions are about the seam between the two: **no
 * mutating call reaches the real player, ever**, and each supported command becomes exactly one
 * transport call.
 *
 * Three things make this exhaustive rather than a sample. The mutating methods are enumerated from the
 * pinned Media3 `Player` interface by reflection, so a Media3 upgrade that adds one fails here until it
 * is handled; Media3's own play/pause button sequences (`Util.handlePlayButtonAction`, which is what a
 * lock-screen Play and a media key run) are executed, not paraphrased; and availability is checked for
 * every `COMMAND_*` constant. The real `MediaSession`, `MediaController` and media keys run on the
 * emulator in `MusicSessionExternalControlTest` (androidTest).
 */
@UnstableApi
class MusicSessionPlayerTest {
    private val transport = RecordingTransport()
    private val real = RealPlayerDouble()
    private val sessionPlayer = MusicSessionPlayer(real.player, transport)

    @Test
    fun `every mutating Player method is overridden, so ForwardingPlayer forwards none of them`() {
        val missing =
            mutators().filterNot { method ->
                runCatching { MusicSessionPlayer::class.java.getDeclaredMethod(method.name, *method.parameterTypes) }.isSuccess
            }
        assertEquals(emptyList(), missing.map(::signature), "these fall through ForwardingPlayer to the real player")
    }

    @Test
    fun `no external command reaches the real player, and each supported one is exactly one transport call`() {
        real.positionMs = 40_000
        real.durationMs = 200_000
        val outcomes =
            mutators().associate { method ->
                transport.calls.clear()
                real.mutations.clear()
                method.invoke(sessionPlayer, *method.parameterTypes.map(::sampleArgument).toTypedArray())
                signature(method) to (transport.calls.toList() to real.mutations.toList())
            }

        val reachedReal = outcomes.filterValues { (_, mutations) -> mutations.isNotEmpty() }.mapValues { it.value.second }
        assertEquals(emptyMap(), reachedReal, "an external command mutated the real player directly")

        val routed = outcomes.mapValues { it.value.first }.filterValues { it.isNotEmpty() }
        assertEquals(EXPECTED_ROUTING, routed, "external command → transport")
    }

    @Test
    fun `Media3's own Play button starts playback from IDLE and from ENDED through the transport alone`() {
        // IDLE, as after the end of the local queue or a stop: Media3 would prepare first if it could.
        real.playbackState = Player.STATE_IDLE
        Util.handlePlayButtonAction(sessionPlayer)
        assertEquals(listOf("play"), transport.calls, "IDLE")
        assertEquals(emptyList(), real.mutations, "IDLE: Media3's prepare reached the real player")

        // ENDED, as when a synchronised follower waits for the leader's NEXT: Media3 seeks to the
        // default position first. That seek is the same leader-ordered seek an in-app tap makes.
        transport.calls.clear()
        real.playbackState = Player.STATE_ENDED
        Util.handlePlayButtonAction(sessionPlayer)
        assertEquals(listOf("seek(0)", "play"), transport.calls, "ENDED")
        assertEquals(emptyList(), real.mutations, "ENDED: Media3's seekToDefaultPosition reached the real player")

        transport.calls.clear()
        real.playbackState = Player.STATE_READY
        Util.handlePlayButtonAction(sessionPlayer)
        assertEquals(listOf("play"), transport.calls, "READY, paused")

        transport.calls.clear()
        real.playWhenReady = true
        Util.handlePlayPauseButtonAction(sessionPlayer)
        Util.handlePauseButtonAction(sessionPlayer)
        assertEquals(listOf("pause", "pause"), transport.calls, "play/pause while playing, then pause")
        assertEquals(emptyList(), real.mutations)
    }

    @Test
    fun `Stop is a synchronised pause, and can never stop one phone`() {
        sessionPlayer.stop()
        assertEquals(listOf("pause"), transport.calls)
        assertEquals(emptyList(), real.mutations, "stop() reached the real player: one phone would stop alone")
    }

    @Test
    fun `fast-forward and rewind become a transport seek by the player's own increments`() {
        real.positionMs = 100_000
        real.durationMs = 110_000
        sessionPlayer.seekForward()
        real.positionMs = 3_000
        sessionPlayer.seekBack()
        real.positionMs = 60_000
        sessionPlayer.seekBack()
        real.positionMs = 10_000
        real.durationMs = C.TIME_UNSET
        sessionPlayer.seekForward()
        assertEquals(listOf("seek(110000)", "seek(0)", "seek(55000)", "seek(25000)"), transport.calls)
        assertEquals(emptyList(), real.mutations, "a fast-forward or rewind seeked the real player directly")
    }

    @Test
    fun `setPlayWhenReady is play or pause, never a direct player flag`() {
        sessionPlayer.playWhenReady = true
        sessionPlayer.playWhenReady = false
        assertEquals(listOf("play", "pause"), transport.calls)
        assertEquals(emptyList(), real.mutations)
    }

    @Test
    fun `a seek or default-position seek to another media item is refused, not re-aimed at the current one`() {
        sessionPlayer.seekTo(3, 5_000)
        sessionPlayer.seekToDefaultPosition(3)
        assertEquals(emptyList(), transport.calls)
        assertEquals(emptyList(), real.mutations)
    }

    @Test
    fun `speed, repeat, shuffle, volume, device volume, media items and prepare change nothing`() {
        with(sessionPlayer) {
            setPlaybackSpeed(2f)
            playbackParameters = PlaybackParameters(0.5f)
            repeatMode = Player.REPEAT_MODE_ALL
            shuffleModeEnabled = true
            volume = 1f
            mute()
            unmute()
            setDeviceVolume(0, 0)
            increaseDeviceVolume(0)
            setDeviceMuted(true, 0)
            setMediaItem(MediaItem.Builder().setMediaId("injected").build())
            addMediaItem(MediaItem.Builder().setMediaId("injected").build())
            clearMediaItems()
            prepare()
            release()
        }
        assertEquals(emptyList(), transport.calls)
        assertEquals(emptyList(), real.mutations)
    }

    @Test
    fun `transport and reads follow the real player, next and previous are forced, and nothing else is offered`() {
        val all = commandConstants()
        assertTrue(all.size >= 35, "premise: the Media3 command table was enumerated")

        real.offered = all.toSet()
        val whenEverythingOffered = all.filter(sessionPlayer::isCommandAvailable).toSet()
        assertEquals(ExternalControlPolicy.GRANTABLE, whenEverythingOffered, "offered with every real command available")

        real.offered = emptySet()
        val whenNothingOffered = all.filter(sessionPlayer::isCommandAvailable).toSet()
        assertEquals(ExternalControlPolicy.FORCED, whenNothingOffered, "offered with no real command available")

        for (blocked in BLOCKED) {
            assertTrue(blocked !in ExternalControlPolicy.GRANTABLE, "command $blocked must never be grantable")
        }
    }

    @Test
    fun `every listener event the real player raises reaches the session exactly as through a plain ForwardingPlayer`() {
        // Every callback except the command set, which is rewritten (Player.Commands needs Android:
        // that rewrite runs on the emulator in MusicSessionExternalControlTest).
        val events = listenerMethods().filterNot { it.name == "onAvailableCommandsChanged" }
        assertTrue(events.size >= 36, "premise: the Media3 Player.Listener interface was enumerated")

        // The baseline is Media3's own ForwardingPlayer, which (for example) maps the deprecated
        // onLoadingChanged to onIsLoadingChanged. The session must receive exactly that, no less.
        val baselineReal = RealPlayerDouble()
        val baseline = deliver(events, object : androidx.media3.common.ForwardingPlayer(baselineReal.player) {}, baselineReal)
        val received = deliver(events, sessionPlayer, real)

        assertEquals(events.size, baseline.size, "premise: the baseline delivered one callback per event")
        assertEquals(baseline, received, "a listener event was swallowed or altered between the real player and the session")
    }

    /** Adds a recording listener to [player], raises every event on what [real] holds, then removes it. */
    private fun deliver(
        events: List<Method>,
        player: Player,
        real: RealPlayerDouble,
    ): List<String> {
        val received = mutableListOf<String>()
        val listener =
            Proxy.newProxyInstance(Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args!![0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "SessionListener"
                    else -> {
                        received += signature(method)
                        null
                    }
                }
            } as Player.Listener
        player.addListener(listener)
        val installed = real.listeners.single()
        for (event in events) {
            event.invoke(installed, *event.parameterTypes.map { listenerArgument(it, real.player) }.toTypedArray())
        }
        player.removeListener(listener)
        assertEquals(emptyList(), real.listeners, "removeListener did not find what addListener added")
        return received
    }

    @Test
    fun `the derived seek targets are Media3's own arithmetic`() {
        assertEquals(25_000, ExternalControlPolicy.seekForwardTarget(10_000, 15_000, C.TIME_UNSET))
        assertEquals(110_000, ExternalControlPolicy.seekForwardTarget(100_000, 15_000, 110_000))
        assertEquals(0, ExternalControlPolicy.seekBackTarget(3_000, 5_000))
        assertEquals(55_000, ExternalControlPolicy.seekBackTarget(60_000, 5_000))
    }

    // --- doubles and helpers -----------------------------------------------------------------------

    private class RecordingTransport : ExternalTransport {
        val calls = mutableListOf<String>()

        override fun play() {
            calls += "play"
        }

        override fun pause() {
            calls += "pause"
        }

        override fun seek(positionMs: Long) {
            calls += "seek($positionMs)"
        }

        override fun next() {
            calls += "next"
        }

        override fun previous() {
            calls += "previous"
        }
    }

    /**
     * The real Media3 player, as far as [MusicSessionPlayer] can tell: answers reads from fields and
     * records every other call. A recorded call is a mutation that bypassed the transport.
     */
    private class RealPlayerDouble {
        var playbackState = Player.STATE_READY
        var playWhenReady = false
        var positionMs = 0L
        var durationMs = 0L
        var offered: Set<Int> = commandConstants().toSet()
        val mutations = mutableListOf<String>()
        val listeners = mutableListOf<Player.Listener>()

        val player: Player =
            Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { proxy, method, args ->
                when (method.name) {
                    "getPlaybackState" -> playbackState
                    "getPlayWhenReady" -> playWhenReady
                    "getCurrentPosition" -> positionMs
                    "getDuration" -> durationMs
                    "getSeekForwardIncrement" -> SEEK_FORWARD_MS
                    "getSeekBackIncrement" -> SEEK_BACK_MS
                    "getCurrentMediaItemIndex" -> 0
                    "getPlaybackSuppressionReason" -> Player.PLAYBACK_SUPPRESSION_REASON_NONE
                    "isCommandAvailable" -> (args!![0] as Int) in offered
                    "addListener" -> listeners.add(args!![0] as Player.Listener).let { null }
                    "removeListener" -> listeners.remove(args!![0] as Player.Listener).let { null }
                    "equals" -> proxy === args!![0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "RealPlayerDouble"
                    else -> {
                        if (!isRead(method)) mutations += signature(method)
                        defaultFor(method.returnType)
                    }
                }
            } as Player
    }

    private companion object {
        const val SEEK_FORWARD_MS = 15_000L
        const val SEEK_BACK_MS = 5_000L

        /** Commands that must never be grantable — the SEC-010 list, spelled out rather than derived. */
        val BLOCKED =
            listOf(
                Player.COMMAND_PREPARE,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_SET_PLAYLIST_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_SET_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_SET_AUDIO_ATTRIBUTES,
                Player.COMMAND_SET_VIDEO_SURFACE,
                Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
                Player.COMMAND_RELEASE,
            )

        /** Every mutator's transport call(s) when invoked with [sampleArgument]s at position 40 s of 200 s. */
        val EXPECTED_ROUTING =
            mapOf(
                "play()" to listOf("play"),
                "pause()" to listOf("pause"),
                "setPlayWhenReady(boolean)" to listOf("play"),
                "stop()" to listOf("pause"),
                "seekTo(long)" to listOf("seek(1000)"),
                "seekTo(int,long)" to listOf("seek(1000)"),
                "seekToDefaultPosition()" to listOf("seek(0)"),
                "seekToDefaultPosition(int)" to listOf("seek(0)"),
                "seekForward()" to listOf("seek(55000)"),
                "seekBack()" to listOf("seek(35000)"),
                "seekToNext()" to listOf("next"),
                "seekToNextMediaItem()" to listOf("next"),
                "seekToPrevious()" to listOf("previous"),
                "seekToPreviousMediaItem()" to listOf("previous"),
            )

        private val READ_PREFIXES = listOf("get", "is", "can", "has")
        private val NOT_PLAYBACK = setOf("addListener", "removeListener")

        fun isRead(method: Method): Boolean =
            READ_PREFIXES.any {
                method.name.startsWith(it) &&
                    method.name.getOrNull(it.length)?.isUpperCase() == true
            }

        /** Every method of the pinned Media3 `Player` interface that can change something. */
        fun mutators(): List<Method> =
            Player::class.java.methods
                .filter { it.declaringClass == Player::class.java && !Modifier.isStatic(it.modifiers) }
                .filterNot { isRead(it) || it.name in NOT_PLAYBACK }
                .sortedBy(::signature)

        fun listenerMethods(): List<Method> =
            Player.Listener::class.java.methods
                .filter { it.declaringClass == Player.Listener::class.java && !Modifier.isStatic(it.modifiers) }
                .sortedBy(::signature)

        fun commandConstants(): List<Int> =
            Player::class.java.fields
                .filter { it.name.startsWith("COMMAND_") && it.name != "COMMAND_INVALID" && it.type == Int::class.javaPrimitiveType }
                .map { it.getInt(null) }
                .distinct()
                .sorted()

        fun signature(method: Method): String = "${method.name}(${method.parameterTypes.joinToString(",") { it.simpleName }})"

        fun sampleArgument(type: Class<*>): Any? =
            when (type) {
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 1_000L
                Boolean::class.javaPrimitiveType -> true
                Float::class.javaPrimitiveType -> 2f
                List::class.java -> listOf(MediaItem.Builder().setMediaId("injected").build())
                MediaItem::class.java -> MediaItem.Builder().setMediaId("injected").build()
                MediaMetadata::class.java -> MediaMetadata.Builder().setTitle("injected").build()
                PlaybackParameters::class.java -> PlaybackParameters(2f)
                TrackSelectionParameters::class.java -> TrackSelectionParameters.Builder().build()
                AudioAttributes::class.java -> AudioAttributes.DEFAULT
                else -> null // android.view surfaces: Media3 declares every one @Nullable
            }

        /**
         * A non-null argument for every `Player.Listener` parameter type: Media3's own constants where it
         * has them, and — for `Player.Events` and `PlaybackException`, whose constructors need Android —
         * an instance allocated without a constructor. The listener under test only forwards it.
         */
        fun listenerArgument(
            type: Class<*>,
            player: Player,
        ): Any? =
            when (type) {
                Player::class.java -> player
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 1_000L
                Boolean::class.javaPrimitiveType -> true
                Float::class.javaPrimitiveType -> 0.5f
                List::class.java -> emptyList<Any>()
                MediaItem::class.java -> MediaItem.Builder().setMediaId("event").build()
                MediaMetadata::class.java -> MediaMetadata.EMPTY
                TrackSelectionParameters::class.java -> TrackSelectionParameters.Builder().build()
                AudioAttributes::class.java -> AudioAttributes.DEFAULT
                PlaybackParameters::class.java -> PlaybackParameters.DEFAULT
                Timeline::class.java -> Timeline.EMPTY
                Tracks::class.java -> Tracks.EMPTY
                DeviceInfo::class.java -> DeviceInfo.UNKNOWN
                VideoSize::class.java -> VideoSize.UNKNOWN
                CueGroup::class.java -> CueGroup.EMPTY_TIME_ZERO
                Metadata::class.java -> Metadata()
                else -> allocateWithoutConstructor(type)
            }

        private fun allocateWithoutConstructor(type: Class<*>): Any {
            val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = field.get(null)
            return checkNotNull(unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
        }

        fun defaultFor(type: Class<*>): Any? =
            when (type) {
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Boolean::class.javaPrimitiveType -> false
                Float::class.javaPrimitiveType -> 0f
                else -> null
            }
    }
}
