package com.ridelink.network.voice

import com.ridelink.core.audiopolicy.IntercomPolicy
import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.core.voice.MediaTransportState
import com.ridelink.core.voice.VoiceEngine
import com.ridelink.core.voice.VoiceEngineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 164 (ADR-021 Amendment A10), at the controller's own seam and deterministically: the
 * consumer is parked by [RecordingVoiceTransport.parkWhen] inside the press's `VOICE_STATE` send — the shape
 * `TransmissionStopUnderStalledWriteTest` produces with a real stalled socket — and the two orderings a
 * timing-based test can only hope to hit are forced:
 *
 * - a release offered **during** the press's own track enable, and
 * - a release the intercom mailbox then coalesces away under a fresh press.
 *
 * The first must leave the track silent; the second must leave it transmitting once the consumer catches up,
 * even though the table's `micMuted` never changed. Mirrored by `VoiceControllerTransmissionStopTests`.
 */
class VoiceControllerTransmissionStopTest {
    /** [FakeVoiceEngine] with a hook run inside every track write, on the writer's own thread. */
    private class HookedEngine(
        val inner: FakeVoiceEngine,
    ) : VoiceEngine by inner {
        @Volatile
        var onTrackWrite: ((Boolean) -> Unit)? = null

        override fun setMicrophoneMuted(muted: Boolean) {
            inner.setMicrophoneMuted(muted)
            onTrackWrite?.invoke(muted)
        }
    }

    private class Rig(
        val controller: VoiceController,
        val engine: HookedEngine,
        val audio: FakeVoiceAudioSession,
        val transport: RecordingVoiceTransport,
    )

    private fun withVoiceUp(body: suspend (Rig) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob())
            try {
                val engine = HookedEngine(FakeVoiceEngine())
                val audio = FakeVoiceAudioSession()
                val transport = RecordingVoiceTransport()
                val controller =
                    VoiceController(
                        scope = scope,
                        engine = engine,
                        audioSession = audio,
                        transport = transport,
                        isLocalLeader = true,
                        localTrackId = "ridelink-voice",
                        newVoiceSessionId = SequencedVoiceSessionIds(VOICE_ID)::next,
                    )
                controller.selectPolicy(IntercomPolicy.MODE_C)
                controller.start()
                awaitThat("createOffer") { "createOffer" in engine.inner.calls }
                engine.inner.emit(VoiceEngineEvent.OfferCreated(vsid(VOICE_ID), "v=0\r\n"))
                awaitThat("offer sent, capture open") { transport.sent.any { it is VoiceSignal.Offer } && audio.isOpen }
                awaitThat("the gate pushed silence on engine start") { engine.inner.muted == true }
                body(Rig(controller, engine, audio, transport))
                controller.shutdown()
            } finally {
                scope.cancel()
            }
        }

    private suspend fun awaitThat(
        what: String,
        condition: () -> Boolean,
    ) {
        try {
            withTimeout(BOUND_MS) { while (!condition()) delay(1) }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out waiting for '$what'", timeout)
        }
    }

    private fun parkThePressState(transport: RecordingVoiceTransport) {
        transport.parkWhen = { it is VoiceSignal.State && it.voiceSessionId == vsid(VOICE_ID) && !it.micMuted }
    }

    @Test
    fun `a release offered during the press's own track enable leaves the track silent while the send is parked`() =
        withVoiceUp { rig ->
            parkThePressState(rig.transport)
            // The release lands inside the very engine call that enables the track for the press.
            rig.engine.onTrackWrite = { muted ->
                if (!muted) {
                    rig.engine.onTrackWrite = null
                    rig.controller.setPushToTalkHeld(false)
                }
            }
            rig.controller.setPushToTalkHeld(true)
            awaitThat("the press's VOICE_STATE parked") { rig.transport.parked }
            assertEquals(true, rig.engine.inner.muted, "a release offered during the enable was overtaken by it")

            rig.transport.release(true)
            awaitThat("the release announced") {
                rig.transport.sent
                    .lastOrNull()
                    .let { it is VoiceSignal.State && it.micMuted }
            }
            assertEquals(true, rig.engine.inner.muted)
            assertEquals(1, rig.audio.openCaptureCount, "the gate never touches the capture device")
            assertEquals(0, rig.audio.closeCaptureCount)
        }

    @Test
    fun `a release coalesced away by a re-press while the send is parked still ends transmitting`() =
        withVoiceUp { rig ->
            parkThePressState(rig.transport)
            rig.controller.setPushToTalkHeld(true)
            awaitThat("the press's VOICE_STATE parked") { rig.transport.parked }
            assertEquals(false, rig.engine.inner.muted, "precondition: the press enabled the track")

            rig.controller.setPushToTalkHeld(false)
            assertEquals(true, rig.engine.inner.muted, "the release silenced the track before it returned")
            rig.controller.setPushToTalkHeld(true)
            delay(SETTLE_MS)
            assertEquals(true, rig.engine.inner.muted, "opening the gate stays the consumer's: nothing enabled it early")

            val callsBefore = rig.engine.inner.calls.size
            rig.transport.release(true)
            // The mailbox kept only the second press; the table's micMuted never changed, so only the
            // consumer's re-assertion can bring the track back.
            awaitThat("the re-press re-enabled the track") { rig.engine.inner.muted == false }
            assertTrue(
                "setMicrophoneMuted(false)" in
                    rig.engine.inner.calls
                        .drop(callsBefore),
            )
            assertFalse(rig.controller.diagnostics.value.micMuted, "wire and track agree: transmitting")
            assertEquals(1, rig.audio.openCaptureCount)
            assertEquals(0, rig.audio.closeCaptureCount)
        }

    /**
     * After the controller has shut down (End Session), nothing that arrives late — a PTT press or an
     * un-mute from the UI, a peer `VOICE_STATE`, an engine callback, a Start — can enable the track, send a
     * frame or reopen capture. The stop path now runs on the producer's own stack, so this pins that it is
     * inert once the track is released.
     */
    @Test
    fun `late PTT, mute, signal and engine callbacks after shutdown enable nothing, send nothing and reopen nothing`() =
        withVoiceUp { rig ->
            rig.controller.setPushToTalkHeld(true)
            awaitThat("the press enabled the track") { rig.engine.inner.muted == false }
            rig.controller.shutdown()
            assertFalse(rig.audio.isOpen, "shutdown released capture")
            val callsBefore = rig.engine.inner.calls.size
            val attemptsBefore = rig.transport.attempted.size
            val opensBefore = rig.audio.openCaptureCount

            rig.controller.setPushToTalkHeld(false)
            rig.controller.setPushToTalkHeld(true)
            rig.controller.setMicrophoneMuted(false)
            rig.controller.submit(VoiceSignal.State(vsid(VOICE_ID), VoiceWireState.ACTIVE, false, VoiceMode.PTT))
            rig.engine.inner.emit(VoiceEngineEvent.TransportStateChanged(vsid(VOICE_ID), MediaTransportState.CONNECTED))
            rig.controller.start()
            delay(SETTLE_MS)

            val late =
                rig.engine.inner.calls
                    .drop(callsBefore)
            assertFalse("setMicrophoneMuted(false)" in late, "a late input enabled the track: $late")
            assertTrue(late.none { it.startsWith("start(") }, "a late input rebuilt the engine: $late")
            assertEquals(attemptsBefore, rig.transport.attempted.size, "a late input sent a frame")
            assertEquals(opensBefore, rig.audio.openCaptureCount, "a late input reopened capture")
            assertFalse(rig.audio.isOpen)
        }

    private companion object {
        const val VOICE_ID = "11111111111111111111111111111111"
        const val BOUND_MS = 5_000L
        const val SETTLE_MS = 100L
    }
}
