package com.ridelink.network.control

import com.ridelink.core.audiopolicy.IntercomPolicy
import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSessionId
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceSignalCodec
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.core.voice.VoiceEngineEvent
import com.ridelink.core.voice.VoiceSignalTransport
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
import com.ridelink.network.voice.FakeVoiceAudioSession
import com.ridelink.network.voice.FakeVoiceEngine
import com.ridelink.network.voice.SequencedVoiceSessionIds
import com.ridelink.network.voice.VoiceController
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 5B.1 acceptance review (STATUS §4 problem 164, ADR-021 Amendment A10): **a local action that stops
 * microphone transmission takes effect without the peer's cooperation and without any network write.**
 *
 * The voice controller has one consumer, and that consumer performs every `VOICE_*` send itself. A PTT press
 * enables the outbound track and then writes its `VOICE_STATE`; if the peer has stopped reading, that write
 * parks — and before this fix the PTT release (or a Mute) queued behind it, so the outbound WebRTC track
 * stayed **enabled** until PROTOCOL §1's keepalive ended the control link (≈6–8 s). The media plane is UDP
 * and does not share the control connection's stall, so an enabled track there is microphone audio leaving
 * this phone after the user let go.
 *
 * Every case here is real TLS 1.3, the real relay and a trusted peer that completed `HELLO` and stopped
 * reading. The engine is a fake, so what is measured is **the outbound track's enabled flag** (the gate
 * ADR-021 defines as "may audio leave"), separately from the control message that announces it — not that
 * the peer stops hearing anything (no media path exists in this test). Timings print as `P164-ANDROID`.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TransmissionStopUnderStalledWriteTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    private class Live(
        val sut: ControlSessionManager,
        val generation: Long,
        val peerSocket: ControlSocket,
        val sutSocket: ControlSocket,
    )

    private class Rig(
        val live: Live,
        val engine: FakeVoiceEngine,
        val audio: FakeVoiceAudioSession,
        val transport: ObservedTransport,
        val controller: VoiceController,
    )

    private fun scenario(block: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            val uncaught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.add(t) })
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    /** A trusted peer that completes `HELLO` and then never reads or writes another byte. */
    private suspend fun silentPeer(scope: CoroutineScope): Live {
        val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        val sut =
            ControlSessionManager(
                scope = scope,
                monotonicNowUs = monotonicNowUs,
                localPeerId = sutPeer.peerId,
                channel = sutPeer.channel(),
                trustedPeers = sutPeer.trustedPeers,
                nowEpochSeconds = { TestTlsSupport.NOW_EPOCH_SECONDS },
            )
        scope.launch(start = CoroutineStart.UNDISPATCHED) { sut.events.collect { } }
        val port = sut.startListening(sutPeer.local)
        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
        return Live(sut, assertNotNull(sut.liveAuthenticatedGeneration), socket, assertNotNull(sut.activeSocket))
    }

    /** Voice up (offer sent, capture open) under [policy], against [live]'s real relay. */
    private suspend fun voiceUp(
        scope: CoroutineScope,
        live: Live,
        policy: IntercomPolicy,
    ): Rig {
        val engine = FakeVoiceEngine()
        val audio = FakeVoiceAudioSession()
        val transport = ObservedTransport(live.sut.voice)
        val controller =
            VoiceController(
                scope = scope,
                engine = engine,
                audioSession = audio,
                transport = transport,
                isLocalLeader = true,
                localTrackId = "ridelink-voice",
                monotonicNowUs = monotonicNowUs,
                newVoiceSessionId = SequencedVoiceSessionIds(VOICE_ID, "22222222222222222222222222222222")::next,
            )
        controller.selectPolicy(policy)
        controller.start(live.generation)
        withTimeout(BOUND_MS) { while ("createOffer" !in engine.calls) delay(POLL_MS) }
        engine.emit(VoiceEngineEvent.OfferCreated(VoiceSessionId(VOICE_ID), SDP))
        withTimeout(BOUND_MS) { while (transport.returned.get() == 0 || !audio.isOpen) delay(POLL_MS) }
        return Rig(live, engine, audio, transport, controller)
    }

    /** Fills the send path through the real relay until a send has not returned for [STALL_MS]. */
    private suspend fun stallSendPath(live: Live): Job {
        val runtimeJob = SupervisorJob()
        val lastReturnNs = AtomicLong(System.nanoTime())
        val signal = VoiceSignal.State(null, VoiceWireState.IDLE, false, VoiceMode.PTT)
        CoroutineScope(Dispatchers.IO + runtimeJob).launch {
            while (isActive) {
                if (!live.sut.voice.send(signal, live.generation)) break
                lastReturnNs.set(System.nanoTime())
            }
        }
        withTimeout(WEDGE_BOUND_MS) { while ((System.nanoTime() - lastReturnNs.get()) / 1_000_000 < STALL_MS) delay(POLL_MS) }
        return runtimeJob
    }

    /** Waits until the controller's own consumer has been parked inside a send for [STALL_MS]. */
    private suspend fun awaitConsumerParked(rig: Rig) {
        withTimeout(BOUND_MS) { while (rig.transport.inFlightForMs() < STALL_MS) delay(POLL_MS) }
    }

    /**
     * Runs [stop] and reports how long the call took and whether the track was already silent when it returned
     * — Android's stop path is synchronous on the caller's stack — then how long until it was silent at all.
     */
    private suspend fun measureStop(
        rig: Rig,
        label: String,
        stop: () -> Unit,
    ): Long? {
        val startedNs = System.nanoTime()
        stop()
        val returnedUs = (System.nanoTime() - startedNs) / 1_000
        val silentOnReturn = rig.engine.muted == true
        val silencedMs = msUntil(KEEPALIVE_SCALE_BOUND_MS) { rig.engine.muted == true }
        println(
            "P164-ANDROID $label behind a stalled write: call returned in ${returnedUs}us, track silent on return: " +
                "$silentOnReturn, silent after ${silencedMs ?: "never"} ms; consumer still parked: ${rig.transport.inFlightForMs() > 0}",
        )
        assertTrue(silentOnReturn, "$label: the outbound track was still enabled when the call returned")
        return silencedMs
    }

    /** Milliseconds until [condition] holds, polling every millisecond; null if it never did within [boundMs]. */
    private suspend fun msUntil(
        boundMs: Long,
        condition: () -> Boolean,
    ): Long? {
        val startedNs = System.nanoTime()
        while ((System.nanoTime() - startedNs) / 1_000_000 < boundMs) {
            if (condition()) return (System.nanoTime() - startedNs) / 1_000_000
            delay(1)
        }
        return if (condition()) boundMs else null
    }

    /**
     * Starts reading the peer's end of the connection again, decoding each `VOICE_STATE` it finds. Returns
     * the decoded states and the reader thread.
     */
    private fun drainPeer(live: Live): Pair<MutableList<VoiceSignal.State>, Thread> {
        val states = CopyOnWriteArrayList<VoiceSignal.State>()
        val reader =
            thread(isDaemon = true) {
                runCatching {
                    runBlocking {
                        while (true) {
                            val read = live.peerSocket.readFrame() as? FrameReadResult.Frame ?: break
                            if (read.envelope.type == "VOICE_STATE") {
                                val parsed = VoiceSignalCodec.parse(read.envelope.type, read.envelope.payload)
                                ((parsed as? VoiceSignalCodec.Result.Parsed)?.signal as? VoiceSignal.State)?.let { states.add(it) }
                            }
                        }
                    }
                }
            }
        return states to reader
    }

    private suspend fun tearDown(
        rig: Rig,
        writer: Job,
    ) {
        withTimeout(SHUTDOWN_BOUND_MS) { rig.live.sut.shutdown() }
        writer.cancelAndJoin()
        withTimeout(SHUTDOWN_BOUND_MS) { rig.controller.shutdown() }
        rig.live.peerSocket.close()
    }

    @Test
    fun `a PTT release while the voice consumer is parked in a stalled write disables the outbound track at once`(): Unit =
        scenario { scope ->
            val rig = voiceUp(scope, silentPeer(scope), IntercomPolicy.MODE_C)
            val writer = stallSendPath(rig.live)
            // The press enables the track and then parks the consumer in its own VOICE_STATE write.
            rig.controller.setPushToTalkHeld(true)
            awaitConsumerParked(rig)
            assertEquals(false, rig.engine.muted, "precondition: the press enabled the outbound track")
            val opensBefore = rig.audio.openCaptureCount

            val silencedMs = measureStop(rig, "PTT release") { rig.controller.setPushToTalkHeld(false) }
            assertNotNull(silencedMs, "the outbound track was still enabled $KEEPALIVE_SCALE_BOUND_MS ms after release")
            assertTrue(silencedMs <= GATE_BOUND_MS, "the outbound track stayed enabled ${silencedMs}ms after release")
            assertEquals(rig.live.generation, rig.live.sut.liveAuthenticatedGeneration, "the gate did not need the link to end")
            assertFalse(rig.live.sutSocket.isClosed)
            assertTrue(rig.transport.inFlightForMs() > 0, "the consumer is still parked: the gate did not wait for the write")
            assertTrue(rig.audio.isOpen, "transmission is gated, the capture device is untouched (ADR-021)")
            assertEquals(opensBefore, rig.audio.openCaptureCount)
            assertEquals(0, rig.audio.closeCaptureCount)
            assertFalse("release" in rig.engine.calls)
            tearDown(rig, writer)
        }

    @Test
    fun `Mute while the voice consumer is parked in a stalled write disables the outbound track at once`(): Unit =
        scenario { scope ->
            val rig = voiceUp(scope, silentPeer(scope), IntercomPolicy.MODE_C)
            val writer = stallSendPath(rig.live)
            rig.controller.setPushToTalkHeld(true)
            awaitConsumerParked(rig)
            assertEquals(false, rig.engine.muted, "precondition: the press enabled the outbound track")

            val silencedMs = measureStop(rig, "Mute (PTT held)") { rig.controller.setMicrophoneMuted(true) }
            assertNotNull(silencedMs, "the outbound track was still enabled $KEEPALIVE_SCALE_BOUND_MS ms after Mute")
            assertTrue(silencedMs <= GATE_BOUND_MS, "the outbound track stayed enabled ${silencedMs}ms after Mute")
            assertEquals(rig.live.generation, rig.live.sut.liveAuthenticatedGeneration)
            assertTrue(rig.audio.isOpen)
            assertEquals(0, rig.audio.closeCaptureCount)
            tearDown(rig, writer)
        }

    /**
     * Mode A (full duplex): the track is enabled with no button held. Mute must still cut it at once — and a
     * PTT "release" (which is what backgrounding the app sends) must **not**, because a continuous policy has
     * no button to release (ADR-021: "never branch on a mode id"; the table decides).
     */
    @Test
    fun `under a continuous policy Mute cuts the track at once and backgrounding does not`(): Unit =
        scenario { scope ->
            val rig = voiceUp(scope, silentPeer(scope), IntercomPolicy.MODE_A)
            withTimeout(BOUND_MS) { while (rig.engine.muted != false) delay(POLL_MS) }
            // Muted while the path is still clear, so that un-muting below is a VOICE_STATE of its own.
            val sentBefore = rig.transport.returned.get()
            rig.controller.setMicrophoneMuted(true)
            withTimeout(BOUND_MS) { while (rig.engine.muted != true || rig.transport.returned.get() == sentBefore) delay(POLL_MS) }
            val writer = stallSendPath(rig.live)
            // Un-mute enables the track and then parks the consumer in its own VOICE_STATE write.
            rig.controller.setMicrophoneMuted(false)
            awaitConsumerParked(rig)
            assertEquals(false, rig.engine.muted, "precondition: continuous transmission")

            rig.controller.onAppBackgrounded()
            delay(SETTLE_MS)
            assertEquals(false, rig.engine.muted, "backgrounding must not cut a continuous policy's transmission")

            val silencedMs = measureStop(rig, "Mute (continuous)") { rig.controller.setMicrophoneMuted(true) }
            assertNotNull(silencedMs)
            assertTrue(silencedMs <= GATE_BOUND_MS, "the outbound track stayed enabled ${silencedMs}ms after Mute")
            tearDown(rig, writer)
        }

    /**
     * Nothing that finishes late re-enables the track: when the parked write finally completes, the consumer
     * catches up — the release is applied, its `VOICE_STATE` says `mic_muted: true`, and no
     * `setMicrophoneMuted(false)` is issued after the release. Then an ordinary press and release still work.
     */
    @Test
    fun `when the stalled write completes nothing re-enables the track and later PTT presses still work`(): Unit =
        scenario { scope ->
            val rig = voiceUp(scope, silentPeer(scope), IntercomPolicy.MODE_C)
            val writer = stallSendPath(rig.live)
            rig.controller.setPushToTalkHeld(true)
            awaitConsumerParked(rig)
            rig.controller.setPushToTalkHeld(false)
            withTimeout(BOUND_MS) { while (rig.engine.muted != true) delay(1) }
            val callsAtRelease = rig.engine.calls.size

            // The peer reads again: every parked write completes, the consumer resumes and catches up.
            writer.cancelAndJoin()
            val (states, reader) = drainPeer(rig.live)
            withTimeout(BOUND_MS) { while (rig.transport.inFlightForMs() > 0) delay(POLL_MS) }
            withTimeout(BOUND_MS) { while (states.none { it.voiceSessionId?.value == VOICE_ID && it.micMuted }) delay(POLL_MS) }
            delay(SETTLE_MS)
            val after = rig.engine.calls.drop(callsAtRelease)
            assertFalse("setMicrophoneMuted(false)" in after, "a late consumer action re-enabled the track: $after")
            assertEquals(true, rig.engine.muted)
            assertEquals(true, rig.controller.diagnostics.value.micMuted, "the wire state agrees with the track")

            // Ordinary PTT, with a cooperative peer, is unchanged.
            rig.controller.setPushToTalkHeld(true)
            withTimeout(BOUND_MS) { while (rig.engine.muted != false) delay(1) }
            rig.controller.setPushToTalkHeld(false)
            withTimeout(BOUND_MS) { while (rig.engine.muted != true) delay(1) }
            assertEquals(1, rig.audio.openCaptureCount)
            assertEquals(0, rig.audio.closeCaptureCount)
            withTimeout(SHUTDOWN_BOUND_MS) { rig.live.sut.shutdown() }
            withTimeout(SHUTDOWN_BOUND_MS) { rig.controller.shutdown() }
            rig.live.peerSocket.close()
            reader.join(BOUND_MS)
        }

    /** Wraps the real relay, recording how long the oldest send has been waiting. */
    private class ObservedTransport(
        private val inner: VoiceSignalTransport,
    ) : VoiceSignalTransport {
        val returned = AtomicInteger()
        private val inFlightSinceNs = AtomicLong(0)

        fun inFlightForMs(): Long = inFlightSinceNs.get().let { if (it == 0L) 0 else (System.nanoTime() - it) / 1_000_000 }

        override suspend fun send(
            signal: VoiceSignal,
            controlGeneration: Long?,
        ): Boolean {
            inFlightSinceNs.compareAndSet(0, System.nanoTime())
            return try {
                inner.send(signal, controlGeneration)
            } finally {
                inFlightSinceNs.set(0)
                returned.incrementAndGet()
            }
        }
    }

    private companion object {
        const val BOUND_MS = 10_000L
        const val WEDGE_BOUND_MS = 30_000L
        const val STALL_MS = 1_000L
        const val POLL_MS = 20L
        const val SETTLE_MS = 200L

        /** The bound a stop of transmission is held to: local, so independent of any network deadline. */
        const val GATE_BOUND_MS = 100L

        /** Long enough to see where the pre-fix delay ended: past PROTOCOL §1's keepalive verdict. */
        const val KEEPALIVE_SCALE_BOUND_MS = 12_000L
        const val SHUTDOWN_BOUND_MS = 5_000L
        const val VOICE_ID = "11111111111111111111111111111111"
        const val SDP = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\na=setup:actpass\r\n"
    }
}
