package com.ridelink.app.service

import android.app.Notification
import android.app.NotificationManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ridelink.app.MainActivity
import com.ridelink.app.RideLinkApplication
import com.ridelink.app.music.LocalQueueEditAdmission
import com.ridelink.app.music.MusicCoordinator
import com.ridelink.app.music.SyncPlaybackGate
import com.ridelink.core.library.LibraryEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import android.media.session.MediaController as PlatformController
import android.media.session.MediaSession as PlatformSession

/**
 * SEC-010 (ADR-022 Amendment A2) through the **real app** on the emulator: the real
 * `MusicCoordinator`, the real `ExoPlayerMusicPlayer`, and the real `MediaSession` that
 * [RideForegroundService] builds, reached the way something outside the app reaches it — a session
 * token read off the posted media notification (what a notification-listener app or SystemUI holds),
 * then a Media3 `MediaController`, a platform `MediaController` (the path SystemUI's media card and a
 * Bluetooth AVRCP target take), and media-button key events (what a helmet's buttons become).
 *
 * Phase A replaces the coordinator's sync gate with [SynchronisedGate] — a gate that says
 * "synchronised mode owns transport" and records what it intercepts — so every transport command is
 * shown to arrive at the leader-ordered path **and nowhere else**: the real ExoPlayer must not move.
 * It then drives the real player, through production's own `sync*` calls, into the two states in
 * which Media3's `Util.handlePlayButtonAction` does more than `play()` — ENDED (a follower holding a
 * finished track for the leader's NEXT) and IDLE (after a synchronised stop) — and proves Play from
 * each reaches the gate and nothing reaches the player. The real gate's own answer (a synchronised
 * PAUSE/SEEK/NEXT on the wire, on both phones) is proved against the real `SyncPlaybackCoordinator`
 * in `SyncPlaybackTransportOwnershipTest` (JVM).
 *
 * Phase B puts the real gate back and proves standalone playback still works from the same
 * controllers and a helmet's keys, that Stop keeps the position, that neither the coexistence gain nor
 * the drift rate can be overwritten from outside, and — after the queue ends, when the service
 * releases the session (Phase 9A.5's lifecycle, unchanged here) — that Play restarts from the top and
 * the re-created session offers transport only.
 *
 * What this does not prove: what SystemUI draws, what a real helmet sends, a live intercom duck, or
 * anything audible — TEST_PLAN "Phase 5B.2" lists those physical checks.
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class MusicSessionExternalControlTest {
    private val app = ApplicationProvider.getApplicationContext<RideLinkApplication>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val controllers = mutableListOf<MediaController>()

    @Test
    fun externalControllersReachOnlyTheCoordinatorAndCannotChangeSpeedVolumeQueueOrStopOnePhone() {
        val music = app.container.getOrThrow().musicCoordinator
        val entry = importFixture(music, "External control")
        val exo = assertNotNull(RideMediaSessionSource.player, "premise: the composition root wired the session player")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val realGate = music.syncGate
            try {
                scenario.onActivity {
                    music.clearQueue()
                    assertTrue(RideForegroundService.startMusicFromVisibleUi(it))
                    assertTrue(music.playNow(entry))
                }
                awaitUntil("the fixture playing") { music.playerState.value.let { it.localEntryId == entry.localEntryId && it.playing } }
                music.pause()
                awaitUntil("the fixture paused") { !onMain { exo.playWhenReady } }

                val platformToken = awaitMediaSessionToken(previous = null)
                val platform = PlatformController(app, platformToken)
                val media3 = connect(platformToken)
                assertOfferedOnlyTransport(media3, platform, "after connecting")

                // A non-unity gain and the drift nudge, written to the real player by their real owners.
                // The gain goes through ADR-027's coexistence owner, which re-asserts it on every
                // playback intent, by the one call ducking also uses (setCoexistenceGain). A gain
                // written to ExoPlayer around that owner is overwritten by it at the next Play/Pause,
                // which is correct and was this test's first draft's mistake. The duck multipliers
                // themselves are pinned by vectors/coexistence/; a live duck needs a live intercom.
                music.setBaseVolumePermille(REDUCED_GAIN_PERMILLE)
                awaitUntil("the coexistence owner applied the gain") { onMain { exo.volume } == REDUCED_GAIN }
                applyNudge(music, exo)

                phaseASynchronised(music, exo, media3, platform, entry)
                phaseBStandalone(scenario, music, exo, media3, platform, platformToken, entry, realGate)
            } finally {
                music.syncGate = realGate
                controllers.forEach { controller -> onMain { controller.release() } }
                runBlocking { music.syncSetRate(1.0) }
                music.setBaseVolumePermille(FULL_GAIN_PERMILLE)
                scenario.onActivity {
                    music.clearQueue()
                    RideForegroundService.stopMusic(it)
                }
                awaitUntil("notifications cleared") { notifications.activeNotifications.isEmpty() }
            }
        }
    }

    /** Synchronised ownership: every transport command is intercepted; the real player never moves. */
    private fun phaseASynchronised(
        music: MusicCoordinator,
        exo: Player,
        media3: MediaController,
        platform: PlatformController,
        entry: LibraryEntry,
    ) {
        val gate = SynchronisedGate()
        music.syncGate = gate
        val before = snapshot(exo)
        // The arithmetic is pinned by the JVM suite; here it only names what each press must ask for.
        val forwardTarget = onMain { ExternalControlPolicy.seekForwardTarget(exo.currentPosition, exo.seekForwardIncrement, exo.duration) }
        val backTarget = onMain { ExternalControlPolicy.seekBackTarget(exo.currentPosition, exo.seekBackIncrement) }

        // Media3 controller (a notification-listener app, Android Auto, a watch).
        expect(gate, listOf("play")) { onMain { media3.play() } }
        expect(gate, listOf("pause")) { onMain { media3.pause() } }
        expect(gate, listOf("pause"), "Stop is a synchronised pause") { onMain { media3.stop() } }
        expect(gate, listOf("seek(500)")) { onMain { media3.seekTo(500) } }
        expect(gate, listOf("seek($forwardTarget)"), "fast-forward") { onMain { media3.seekForward() } }
        expect(gate, listOf("seek($backTarget)"), "rewind") { onMain { media3.seekBack() } }
        expect(gate, listOf("seek(0)"), "seek to default position") { onMain { media3.seekToDefaultPosition() } }
        expect(gate, listOf("next")) { onMain { media3.seekToNext() } }
        expect(gate, listOf("previous")) { onMain { media3.seekToPrevious() } }
        expect(gate, listOf("play"), "setPlayWhenReady(true)") { onMain { media3.playWhenReady = true } }
        expect(gate, listOf("pause"), "setPlayWhenReady(false)") { onMain { media3.playWhenReady = false } }

        // Platform controller: SystemUI's media card and a Bluetooth AVRCP target.
        val transport = platform.transportControls
        expect(gate, listOf("play"), "platform play") { transport.play() }
        expect(gate, listOf("pause"), "platform stop") { transport.stop() }
        expect(gate, listOf("seek($forwardTarget)"), "platform fast-forward") { transport.fastForward() }
        expect(gate, listOf("seek($backTarget)"), "platform rewind") { transport.rewind() }
        expect(gate, listOf("seek(300)"), "platform seek") { transport.seekTo(300) }
        expect(gate, listOf("next"), "platform next") { transport.skipToNext() }

        // Media keys: what a helmet's buttons arrive as.
        expect(gate, listOf("pause"), "KEYCODE_MEDIA_STOP") { platform.press(KeyEvent.KEYCODE_MEDIA_STOP) }
        expect(gate, listOf("seek($forwardTarget)"), "KEYCODE_MEDIA_FAST_FORWARD") { platform.press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) }
        expect(gate, listOf("seek($backTarget)"), "KEYCODE_MEDIA_REWIND") { platform.press(KeyEvent.KEYCODE_MEDIA_REWIND) }
        expect(gate, listOf("next"), "KEYCODE_MEDIA_NEXT") { platform.press(KeyEvent.KEYCODE_MEDIA_NEXT) }
        expect(gate, listOf("previous"), "KEYCODE_MEDIA_PREVIOUS") { platform.press(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
        expect(gate, listOf("play"), "KEYCODE_MEDIA_PLAY") { platform.press(KeyEvent.KEYCODE_MEDIA_PLAY) }
        // The single-button helmet key. The real player is paused (the gate took every Play above), so
        // it toggles to Play. A bare KEYCODE_MEDIA_PAUSE is *not* sent here: with the real player
        // paused the session advertises no ACTION_PAUSE, and because RideLink posts its own media
        // notification (ADR-022 A1) no Media3 notification controller is connected, so the framework's
        // default key handling drops it — "pause while paused". Phase B sends it while playing.
        expect(gate, listOf("play"), "KEYCODE_MEDIA_PLAY_PAUSE") { platform.press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }

        // Everything that is not transport, through both controller kinds. A well-behaved Media3
        // controller drops these itself; the platform path delivers what it can to the session.
        onMain {
            media3.setPlaybackSpeed(2f)
            media3.playbackParameters = PlaybackParameters(0.5f)
            media3.repeatMode = Player.REPEAT_MODE_ALL
            media3.shuffleModeEnabled = true
            media3.volume = 1f
            media3.setDeviceVolume(0, 0)
            media3.setMediaItem(
                MediaItem
                    .Builder()
                    .setMediaId("injected")
                    .setUri(Uri.EMPTY)
                    .build(),
            )
            media3.addMediaItem(
                MediaItem
                    .Builder()
                    .setMediaId("injected")
                    .setUri(Uri.EMPTY)
                    .build(),
            )
            media3.clearMediaItems()
            media3.prepare()
        }
        transport.setPlaybackSpeed(2f)
        transport.prepare()
        SystemClock.sleep(SETTLE_MS) // nothing to await: the point is that nothing happens

        assertEquals(EXPECTED_SYNCHRONISED_INTERCEPTS, gate.size(), "every transport command was intercepted once: ${gate.calls}")
        assertEquals(before, snapshot(exo), "an external command changed the real player while synchronised mode owned transport")
        assertOfferedOnlyTransport(media3, platform, "while synchronised")

        // ENDED: production's own applied PLAY runs the track out, and the stand-in follower holds it
        // for the leader's NEXT (interceptTrackEnded), so the item stays current and the session stays.
        // Media3's Play from ENDED is seekToDefaultPosition() then play(): both must reach the gate.
        runBlocking {
            music.syncSeek(0)
            music.syncStart()
        }
        awaitUntil("the real player ran the track out to ENDED", ENDED_TIMEOUT_MS) { onMain { exo.playbackState } == Player.STATE_ENDED }
        assertEquals(
            entry.localEntryId,
            music.queueState.value.currentItem
                ?.localEntryId,
            "premise: the follower held the ended track",
        )
        val atEnd = snapshot(exo)
        expect(gate, listOf("seek(0)", "play"), "Media3 Play from ENDED") { onMain { media3.play() } }
        expect(gate, listOf("seek(0)", "play"), "platform Play from ENDED") { transport.play() }
        expect(gate, listOf("seek(0)", "play"), "KEYCODE_MEDIA_PLAY from ENDED") { platform.press(KeyEvent.KEYCODE_MEDIA_PLAY) }
        assertEquals(atEnd, snapshot(exo), "a Play from ENDED reached the real player")

        // IDLE: production's own applied STOP. Media3's Play from IDLE prepares first only if PREPARE
        // is offered; it is not, so the Play is the whole of it and the player stays unprepared.
        runBlocking { music.syncStop() }
        awaitUntil("the real player IDLE after a synchronised stop") { onMain { exo.playbackState } == Player.STATE_IDLE }
        expect(gate, listOf("play"), "Media3 Play from IDLE") { onMain { media3.play() } }
        expect(gate, listOf("play"), "platform Play from IDLE") { transport.play() }
        expect(gate, listOf("play"), "KEYCODE_MEDIA_PLAY from IDLE") { platform.press(KeyEvent.KEYCODE_MEDIA_PLAY) }
        assertEquals(Player.STATE_IDLE, onMain { exo.playbackState }, "a Play from IDLE prepared the real player")
        assertOfferedOnlyTransport(media3, platform, "at IDLE")
    }

    /** Standalone: the same controllers drive local playback; after the queue ends, Play restarts it. */
    @Suppress("LongParameterList")
    private fun phaseBStandalone(
        scenario: ActivityScenario<MainActivity>,
        music: MusicCoordinator,
        exo: Player,
        media3: MediaController,
        platform: PlatformController,
        platformToken: PlatformSession.Token,
        entry: LibraryEntry,
        realGate: SyncPlaybackGate?,
    ) {
        music.syncGate = realGate
        // Phase A's synchronised STOP left the player unprepared; reselect as the library screen does.
        scenario.onActivity { assertTrue(music.playNow(entry)) }
        awaitUntil(
            "the fixture reloaded and playing",
        ) { music.playerState.value.let { it.localEntryId == entry.localEntryId && it.playing } }
        applyNudge(music, exo)

        platform.press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        awaitUntil("standalone Pause from a helmet's PAUSE key while playing") { !music.playerState.value.playing }

        // The fixture is about half a second long; each Play starts from the top so it cannot end
        // underneath an assertion. The in-app seek is the same coordinator call a controller's is.
        music.seek(0)
        onMain { media3.play() }
        awaitUntil("standalone Play from a controller") { music.playerState.value.playing }
        onMain { media3.stop() }
        awaitUntil("standalone Stop from a controller") { !music.playerState.value.playing }
        assertNotEquals(Player.STATE_IDLE, onMain { exo.playbackState }, "Stop must pause, never stop and unload the player")
        assertEquals(
            entry.localEntryId,
            music.queueState.value.currentItem
                ?.localEntryId,
            "Stop must keep the queue position",
        )

        // Read before the queue ends: a local Stop deliberately resets the rate to 1.0 (Phase 5 §38).
        assertEquals(REDUCED_GAIN, onMain { exo.volume }, "a controller overwrote the coexistence gain")
        assertEquals(NUDGED_RATE.toFloat(), onMain { exo.playbackParameters.speed }, "a controller overwrote the drift rate")

        music.seek(0)
        platform.press(KeyEvent.KEYCODE_MEDIA_PLAY)
        awaitUntil("standalone Play from a media key") { music.playerState.value.playing }

        // The queue ends. Nothing is selected any more, so the service lets the session go and every
        // external controller with it (Phase 9A.5's lifecycle; this change does not touch it).
        awaitUntil("the queue ended", ENDED_TIMEOUT_MS) { music.queueState.value.currentItem == null && !music.playerState.value.playing }
        awaitUntil("the session released with the queue") { !onMain { media3.isConnected } }

        // Playback after the queue ended: Play restarts it from the top, and the session it brings
        // back offers transport only and routes it to the coordinator like the first one did.
        scenario.onActivity { music.play() }
        awaitUntil("Play after the queue ended restarts it from the top") {
            music.queueState.value.currentItem
                ?.localEntryId == entry.localEntryId &&
                music.playerState.value.playing
        }
        val newToken = awaitMediaSessionToken(previous = platformToken)
        val newMedia3 = connect(newToken)
        assertOfferedOnlyTransport(newMedia3, PlatformController(app, newToken), "on the session re-created after the queue ended")
        onMain { newMedia3.pause() }
        awaitUntil("the re-created session's controller pauses through the coordinator") { !music.playerState.value.playing }
    }

    private fun applyNudge(
        music: MusicCoordinator,
        exo: Player,
    ) {
        runBlocking { music.syncSetRate(NUDGED_RATE) }
        awaitUntil("the drift nudge applied") { onMain { exo.playbackParameters.speed } == NUDGED_RATE.toFloat() }
    }

    // --- helpers -----------------------------------------------------------------------------------

    private data class PlayerSnapshot(
        val playWhenReady: Boolean,
        val playbackState: Int,
        val positionMs: Long,
        val durationMs: Long,
        val mediaItemCount: Int,
        val mediaId: String?,
        val speed: Float,
        val repeatMode: Int,
        val shuffle: Boolean,
        val volume: Float,
    )

    private fun snapshot(exo: Player): PlayerSnapshot =
        onMain {
            PlayerSnapshot(
                playWhenReady = exo.playWhenReady,
                playbackState = exo.playbackState,
                positionMs = exo.currentPosition,
                durationMs = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L,
                mediaItemCount = exo.mediaItemCount,
                mediaId = exo.currentMediaItem?.mediaId,
                speed = exo.playbackParameters.speed,
                repeatMode = exo.repeatMode,
                shuffle = exo.shuffleModeEnabled,
                volume = exo.volume,
            )
        }

    private fun assertOfferedOnlyTransport(
        media3: MediaController,
        platform: PlatformController,
        moment: String,
    ) {
        val offered = onMain { media3.availableCommands }
        val all = (1..MAX_COMMAND).filter { onMain { offered.contains(it) } }.toSet()
        assertTrue(all.isNotEmpty(), "$moment: premise: the controller was offered something")
        // COMMAND_RELEASE is the one exception, and it is the controller's own: Media3 1.11's
        // MediaControllerImplBase.createIntersectedCommandsWithControllerOverrides adds it to every
        // controller's view so a controller can always release *itself*, and the session answers a
        // controller's release with ConnectedControllersManager.removeController — never the player.
        assertEquals(emptySet(), all - ExternalControlPolicy.GRANTABLE - Player.COMMAND_RELEASE, "$moment: offered beyond transport")
        for (command in listOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
        )) {
            assertTrue(command in all, "$moment: transport command $command not offered")
        }
        val actions = assertNotNull(platform.playbackState, "$moment: no platform PlaybackState").actions
        for ((name, action) in FORBIDDEN_ACTIONS) assertEquals(0L, actions and action, "$moment: platform action $name offered")
        for ((name, action) in REQUIRED_ACTIONS) assertNotEquals(0L, actions and action, "$moment: platform action $name missing")
    }

    private fun expect(
        gate: SynchronisedGate,
        calls: List<String>,
        what: String = calls.joinToString(),
        action: () -> Unit,
    ) {
        val before = gate.size()
        action()
        awaitUntil("$what intercepted as $calls") { gate.size() >= before + calls.size }
        SystemClock.sleep(SETTLE_MS) // a further effect from one command would land here
        assertEquals(calls, gate.callsSince(before), "$what: exactly the intercepted transport calls")
    }

    private fun PlatformController.press(keyCode: Int) {
        dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun connect(platformToken: PlatformSession.Token): MediaController {
        val token = SessionToken.createSessionToken(app, platformToken).get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val future = onMain { MediaController.Builder(app, token).buildAsync() }
        return future.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).also { controllers += it }
    }

    /** The token every external controller starts from: the one on the posted media notification. */
    private fun awaitMediaSessionToken(previous: PlatformSession.Token?): PlatformSession.Token {
        var token: PlatformSession.Token? = null
        awaitUntil("a media notification carrying a session token") {
            token =
                notifications.activeNotifications
                    .firstOrNull { it.id == MEDIA_ID }
                    ?.notification
                    ?.extras
                    ?.getParcelable(Notification.EXTRA_MEDIA_SESSION, PlatformSession.Token::class.java)
                    ?.takeIf { it != previous }
            token != null
        }
        return checkNotNull(token)
    }

    private fun importFixture(
        music: MusicCoordinator,
        title: String,
    ): LibraryEntry {
        val dir = File(app.filesDir, "external-control-fixtures").apply { mkdirs() }
        val file = File(dir, "$title.m4a")
        instrumentation.context.assets
            .open("no_metadata.m4a")
            .use { input -> file.outputStream().use { input.copyTo(it) } }
        music.imports.importFiles(listOf(Uri.fromFile(file)))
        return runBlocking {
            withTimeout(TIMEOUT_MS) { music.libraryEntries.first { rows -> rows.any { it.track.title == title } } }
        }.first { it.track.title == title }
    }

    private fun <T> onMain(block: () -> T): T {
        val result = arrayOfNulls<Any>(1)
        instrumentation.runOnMainSync { result[0] = block() }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    private fun awaitUntil(
        what: String,
        timeoutMs: Long = TIMEOUT_MS,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(POLL_MS)
        }
        fail("timed out waiting for $what")
    }

    /** Synchronised mode owns transport: every press is intercepted (and recorded), no local edit is admitted. */
    private class SynchronisedGate : SyncPlaybackGate {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun size() = calls.size

        fun callsSince(index: Int) = synchronized(calls) { calls.drop(index) }

        override fun interceptPlay() = calls.add("play")

        override fun interceptPause() = calls.add("pause")

        override fun interceptSeek(positionMs: Long) = calls.add("seek($positionMs)")

        override fun interceptNext() = calls.add("next")

        override fun interceptPrevious() = calls.add("previous")

        override fun interceptTrackEnded() = true

        override fun localQueueLocked() = true

        override fun admitLocalQueueEdit(): LocalQueueEditAdmission? = null

        override fun isLocalQueueEditStillValid(admission: LocalQueueEditAdmission) = false
    }

    private companion object {
        const val MEDIA_ID = 2
        const val MAX_COMMAND = 40
        const val REDUCED_GAIN_PERMILLE = 250
        const val FULL_GAIN_PERMILLE = 1000
        const val REDUCED_GAIN = 0.25f
        const val NUDGED_RATE = 1.002
        const val EXPECTED_SYNCHRONISED_INTERCEPTS = 24
        const val TIMEOUT_MS = 15_000L
        const val ENDED_TIMEOUT_MS = 30_000L
        const val SETTLE_MS = 300L
        const val POLL_MS = 50L

        // Session-compat bits with no platform constant (PlaybackStateCompat.ACTION_SET_REPEAT_MODE
        // and ACTION_SET_SHUFFLE_MODE); Media3's legacy stub publishes them in the platform actions.
        const val ACTION_SET_REPEAT_MODE = 1L shl 18
        const val ACTION_SET_SHUFFLE_MODE = 1L shl 21

        val FORBIDDEN_ACTIONS =
            mapOf(
                "SET_PLAYBACK_SPEED" to PlaybackState.ACTION_SET_PLAYBACK_SPEED,
                "SET_REPEAT_MODE" to ACTION_SET_REPEAT_MODE,
                "SET_SHUFFLE_MODE" to ACTION_SET_SHUFFLE_MODE,
                "PREPARE" to PlaybackState.ACTION_PREPARE,
                "SKIP_TO_QUEUE_ITEM" to PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM,
                "PLAY_FROM_URI" to PlaybackState.ACTION_PLAY_FROM_URI,
                "PLAY_FROM_MEDIA_ID" to PlaybackState.ACTION_PLAY_FROM_MEDIA_ID,
            )
        val REQUIRED_ACTIONS =
            mapOf(
                "PLAY_PAUSE" to PlaybackState.ACTION_PLAY_PAUSE,
                "STOP" to PlaybackState.ACTION_STOP,
                "SKIP_TO_NEXT" to PlaybackState.ACTION_SKIP_TO_NEXT,
                "SKIP_TO_PREVIOUS" to PlaybackState.ACTION_SKIP_TO_PREVIOUS,
            )
    }
}
