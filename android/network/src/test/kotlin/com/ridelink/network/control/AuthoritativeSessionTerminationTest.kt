package com.ridelink.network.control

import com.ridelink.core.model.TransferId
import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSessionId
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.core.voice.VoiceEngineEvent
import com.ridelink.core.voice.VoiceSignalTransport
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
import com.ridelink.network.transfer.BulkTokenTable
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 158, ADR-031 §1–§3: **local session termination never depends on the peer.**
 *
 * [StalledPeerTerminationTest] and [KeepaliveLivenessTest] are the regressions that also run against the
 * pre-fix sources; this file pins the shape of the fix itself — [ControlSessionManager.beginShutdown]'s
 * synchronous retirement and what it guarantees — over real TLS 1.3 with real identity keys and a real
 * monotonic clock. Timings are printed with a `P158-ANDROID` prefix for STATUS §4 problem 158's table.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AuthoritativeSessionTerminationTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    private class Live(
        val sut: ControlSessionManager,
        val generation: Long,
        val events: MutableList<ControlEvent>,
        val peerSocket: ControlSocket,
        val sutSocket: ControlSocket,
        val sutPeer: TestPeer,
        val peer: TestPeer,
        val listenerPort: Int,
    ) {
        fun losses(): List<ControlEvent.LinkLost> = synchronized(events) { events.filterIsInstance<ControlEvent.LinkLost>() }

        fun connects(): Int = synchronized(events) { events.count { it is ControlEvent.Connected } }
    }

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

    private fun observe(
        scope: CoroutineScope,
        manager: ControlSessionManager,
    ): MutableList<ControlEvent> {
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.events.collect { events.add(it) } }
        return events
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
        val events = observe(scope, sut)
        val port = sut.startListening(sutPeer.local)
        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
        return Live(
            sut,
            assertNotNull(sut.liveAuthenticatedGeneration),
            events,
            socket,
            assertNotNull(sut.activeSocket),
            sutPeer,
            peer,
            port,
        )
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

    private fun msSince(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000

    @Test
    fun `beginShutdown retires authority synchronously, abandons a parked write, announces once and closes within the deadline`(): Unit =
        scenario { scope ->
            val live = silentPeer(scope)
            try {
                val writer = stallSendPath(live)
                val startedNs = System.nanoTime()
                val retired = live.sut.beginShutdown()
                val retiredUs = (System.nanoTime() - startedNs) / 1_000
                assertEquals(live.generation, retired, "it reports the generation it retired")
                assertNull(live.sut.liveAuthenticatedGeneration, "authority is gone when it returns")
                assertNull(live.sut.currentPeerSpki, "nothing may dial the bulk plane to this peer any more")
                assertEquals(live.generation, live.sut.currentAuthGeneration, "the counter is unchanged — why liveness is what bulk checks")
                assertEquals(LinkLossReason.USER_ENDED, live.losses().single().reason)
                assertEquals(live.generation, live.losses().single().retiredAuthGeneration)

                withTimeout(RELEASE_BOUND_MS) { writer.cancelAndJoin() }
                val writerReleasedMs = msSince(startedNs)
                withTimeout(SHUTDOWN_BOUND_MS) { while (!live.sutSocket.isClosed) delay(5) }
                val closedMs = msSince(startedNs)
                withTimeout(SHUTDOWN_BOUND_MS) { live.sut.shutdown() }
                val totalMs = msSince(startedNs)
                println(
                    "P158-ANDROID non-cooperative End: authority retired in ${retiredUs}us, parked write released after " +
                        "${writerReleasedMs}ms, transport closed after ${closedMs}ms, shutdown complete after ${totalMs}ms",
                )
                assertTrue(closedMs < SHUTDOWN_BOUND_MS, "closed after ${closedMs}ms")
                assertEquals(1, live.losses().size, "shutdown after beginShutdown announces nothing more")
                assertEquals(0, live.sut.keepalive.heldPings, "no PING outlives the session")
                assertEquals(0, live.sut.keepalive.pendingWaiters)
                assertFalse(live.sut.keepalive.keepaliveRunning)
            } finally {
                live.peerSocket.close()
            }
        }

    /**
     * Phase 5A probe B2 with the real relay: the voice controller's consumer is parked inside a `VOICE_STATE`
     * write the peer will never drain, so its `StopRequested` — and the capture release it carries — cannot
     * run until that write returns. Retiring authority returns it at once; the closing `VOICE_STATE` then
     * meets a retired lifetime and is refused rather than written.
     */
    @Test
    fun `a voice controller parked in a stalled write releases capture as soon as authority is retired`(): Unit =
        scenario { scope ->
            val live = silentPeer(scope)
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
            try {
                controller.start(live.generation)
                withTimeout(BOUND_MS) { while ("createOffer" !in engine.calls) delay(POLL_MS) }
                engine.emit(VoiceEngineEvent.OfferCreated(VoiceSessionId(VOICE_ID), SDP))
                withTimeout(BOUND_MS) { while (transport.returned.get() == 0 || !audio.isOpen) delay(POLL_MS) }

                val writer = stallSendPath(live)
                // A PTT press is a VOICE_STATE (`mic_muted: false`): the consumer now parks behind the stalled
                // transport — with the outbound track already enabled, which is the case End must cut off.
                controller.setPushToTalkHeld(true)
                withTimeout(BOUND_MS) { while (transport.inFlightForMs() < STALL_MS) delay(POLL_MS) }
                assertTrue(audio.isOpen, "the scenario needs capture open while the consumer is parked")

                val startedNs = System.nanoTime()
                live.sut.beginShutdown()
                controller.stop()
                withTimeout(RELEASE_BOUND_MS) { while (audio.isOpen) delay(1) }
                val releasedMs = msSince(startedNs)
                assertTrue("release" in engine.calls, "the capture device was released")
                assertFalse(live.sutSocket.isClosed, "released while the courtesy BYE was still inside its deadline")
                assertTrue(live.sut.voice.droppedRetiredGenerationOutbound > 0, "the closing VOICE_STATE was refused, not written")
                withTimeout(RELEASE_BOUND_MS) { controller.shutdown() }
                println("P158-ANDROID non-cooperative End: capture released ${releasedMs}ms after End (BYE deadline 1000ms)")
                writer.cancelAndJoin()
                live.sut.shutdown()
            } finally {
                live.peerSocket.close()
            }
        }

    @Test
    fun `End Session racing a transport failure announces exactly one boundary, every time`(): Unit =
        scenario { scope ->
            val outcomes = mutableMapOf<LinkLossReason, Int>()
            repeat(RACE_ROUNDS) { round ->
                val live = silentPeer(scope)
                val start = CountDownLatch(1)
                val ender =
                    thread {
                        start.await()
                        live.sut.beginShutdown()
                    }
                val failure =
                    thread {
                        start.await()
                        live.sutSocket.close()
                    }
                start.countDown()
                ender.join()
                failure.join()
                withTimeout(SHUTDOWN_BOUND_MS) { live.sut.shutdown() }
                delay(SETTLE_MS)
                val losses = live.losses()
                assertEquals(1, losses.size, "round $round: one boundary for one ended lifetime, was $losses")
                assertEquals(live.generation, losses.single().retiredAuthGeneration, "round $round")
                assertNull(live.sut.liveAuthenticatedGeneration, "round $round")
                assertEquals(1, live.connects(), "round $round: nothing reconnected")
                outcomes.merge(losses.single().reason, 1, Int::plus)
                live.peerSocket.close()
            }
            println("P158-ANDROID End vs transport failure, $RACE_ROUNDS rounds: boundary owner $outcomes")

            // The other ordering, made deterministic: the transport fails and is announced first; End then
            // finds nothing left to retire and announces nothing.
            val live = silentPeer(scope)
            live.sutSocket.close()
            withTimeout(BOUND_MS) { while (live.losses().isEmpty()) delay(POLL_MS) }
            assertNull(live.sut.beginShutdown(), "nothing authenticated was left for End Session to retire")
            withTimeout(SHUTDOWN_BOUND_MS) { live.sut.shutdown() }
            delay(SETTLE_MS)
            assertEquals(listOf(LinkLossReason.NETWORK), live.losses().map { it.reason }, "still exactly one boundary")
            assertEquals(live.generation, live.losses().single().retiredAuthGeneration)
            live.peerSocket.close()
        }

    @Test
    fun `repeated and concurrent End Session requests send one BYE, announce once and all return`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val port = sut.startListening(sutPeer.local)
            val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            val byes = AtomicInteger()
            val reader =
                thread(isDaemon = true) {
                    runCatching {
                        runBlocking {
                            while (true) {
                                val read = socket.readFrame() as? FrameReadResult.Frame ?: break
                                if (read.envelope.type == "BYE") byes.incrementAndGet()
                            }
                        }
                    }
                }
            val start = CountDownLatch(1)
            val enders =
                (1..3).map {
                    thread {
                        start.await()
                        sut.beginShutdown()
                    }
                }
            val shutdowns =
                (1..2).map {
                    scope.async {
                        start.await()
                        sut.shutdown()
                    }
                }
            start.countDown()
            enders.forEach { it.join() }
            withTimeout(SHUTDOWN_BOUND_MS) { shutdowns.awaitAll() }
            reader.join(BOUND_MS)
            val losses = synchronized(events) { events.filterIsInstance<ControlEvent.LinkLost>() }
            assertEquals(listOf(LinkLossReason.USER_ENDED), losses.map { it.reason }, "one boundary")
            assertEquals(1, byes.get(), "one courtesy BYE however many times End was pressed")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            socket.close()
        }

    @Test
    fun `a promotion arriving after End Session cannot reactivate it, nor can a reconnect ladder started after it`(): Unit =
        scenario { scope ->
            val live = silentPeer(scope)
            live.sut.beginShutdown()
            // The listener is still open until `shutdown()`: a trusted phone dialling in now completes TLS
            // and HELLO, and must still be refused — the lifetime is latched.
            val (late, lateOutcome) = HostileHosts.helloAs(live.peer, live.listenerPort, PEER_HOST, monotonicNowUs)
            if (lateOutcome is HandshakeOutcome.Success) {
                assertIs<FrameReadResult.ConnectionClosed>(withTimeout(BOUND_MS) { late.readFrame() }, "the late dial was closed")
            }
            late.close()
            // A ladder started after End (here at a port nothing listens on) must not run at all.
            live.sut.beginReconnect(live.sutPeer.local, PEER_HOST, UNUSED_PORT)
            delay(LADDER_SETTLE_MS)
            assertNull(live.sut.liveAuthenticatedGeneration, "nothing authenticated after End")
            assertEquals(1, live.connects(), "no Connected after End")
            assertEquals(0, live.sut.reconnectCount, "no ladder ran after End")
            live.sut.shutdown()
            live.peerSocket.close()
        }

    @Test
    fun `End Session during a reconnect stops the ladder and nothing reconnects`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            sut.startListening(sutPeer.local)
            val peerPort = other.startListening(peer.local)
            sut.connectTo(PEER_HOST, peerPort, sutPeer.local)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            // An abrupt drop from the peer's side: no BYE, so this side sees a network loss and reconnects.
            assertNotNull(other.activeSocket).close()
            withTimeout(BOUND_MS) { while (synchronized(events) { events.none { it is ControlEvent.LinkLost } }) delay(POLL_MS) }
            sut.beginReconnect(sutPeer.local, PEER_HOST, peerPort) // what SessionCoordinator does on NETWORK
            val startedNs = System.nanoTime()
            sut.beginShutdown()
            val endedUs = (System.nanoTime() - startedNs) / 1_000
            delay(LADDER_SETTLE_MS) // past the first rung (0.5 s ± 20 %) and a full handshake
            val connects = synchronized(events) { events.count { it is ControlEvent.Connected } }
            assertEquals(1, connects, "the ladder must not reconnect a session the user ended")
            assertNull(sut.liveAuthenticatedGeneration)
            println("P158-ANDROID End during reconnect: retired in ${endedUs}us; no reconnect within ${LADDER_SETTLE_MS}ms")
            sut.shutdown()
            other.shutdown()
        }

    @Test
    fun `a cooperative peer receives the BYE at once, and a later legitimate session authenticates afresh`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val sutEvents = observe(scope, sut)
            val peerEvents = observe(scope, other)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            val first = assertNotNull(sut.liveAuthenticatedGeneration)

            val startedNs = System.nanoTime()
            sut.beginShutdown()
            val retiredUs = (System.nanoTime() - startedNs) / 1_000
            withTimeout(BOUND_MS) { while (synchronized(peerEvents) { peerEvents.none { it is ControlEvent.LinkLost } }) delay(1) }
            val peerToldMs = msSince(startedNs)
            assertEquals(
                LinkLossReason.BYE,
                synchronized(peerEvents) { peerEvents.filterIsInstance<ControlEvent.LinkLost>().first().reason },
                "the cooperative peer ended on the BYE, not on a bare close it would reconnect from",
            )
            sut.shutdown()
            val totalMs = msSince(startedNs)
            println(
                "P158-ANDROID cooperative End: authority retired in ${retiredUs}us, peer had the BYE after ${peerToldMs}ms, " +
                    "shutdown complete after ${totalMs}ms",
            )
            assertTrue(totalMs < COOPERATIVE_BOUND_MS, "a reading peer must not cost the BYE deadline: ${totalMs}ms")

            // A new listening lifetime: the latch reopens and the same trusted peer authenticates afresh.
            val again = sut.startListening(sutPeer.local)
            other.connectTo(PEER_HOST, again, peer.local)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            assertEquals(first + 1, sut.liveAuthenticatedGeneration, "a fresh generation, never the ended one")
            withTimeout(BOUND_MS) {
                while (synchronized(sutEvents) { sutEvents.count { it is ControlEvent.Connected } } <
                    2
                ) {
                    delay(POLL_MS)
                }
            }
            sut.shutdown()
            other.shutdown()
        }

    @Test
    fun `a bulk token minted under the session stops validating the instant End Session retires it`(): Unit =
        scenario { scope ->
            val live = silentPeer(scope)
            val tokens = BulkTokenTable(monotonicNowUs)
            val transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5D")
            val token = tokens.issue(transferId, live.sut.currentAuthGeneration)

            fun liveGeneration() = live.sut.liveAuthenticatedGeneration ?: Long.MIN_VALUE
            assertTrue(tokens.isAuthorizable(transferId, liveGeneration()), "valid while the session is")
            val startedNs = System.nanoTime()
            live.sut.beginShutdown()
            assertFalse(tokens.isAuthorizable(transferId, liveGeneration()), "dead the moment authority is retired")
            assertFalse(tokens.validateAndConsume(transferId, token, liveGeneration()), "and refused if presented")
            println("P158-ANDROID transfer authorisation invalid ${(System.nanoTime() - startedNs) / 1_000}us after End")
            live.sut.shutdown()
            live.peerSocket.close()
        }

    /** A real, connected [ControlSocket] for the slot's record — nothing is ever written on it. */
    private fun placeholderSocket(): ControlSocket {
        val server = ServerSocket(0)
        val client = Socket(PEER_HOST, server.localPort)
        server.accept()
        server.close()
        return ControlSocket(client, isInitiator = true, ioDispatcher = Dispatchers.IO, security = null)
    }

    @Test
    fun `the authenticated slot refuses and retires a record installed after End Session latched it`() {
        val slot = AuthenticatedSlot()
        val placeholder = AuthenticatedConnection(placeholderSocket(), 1)
        assertTrue(slot.install(placeholder))
        assertEquals(placeholder, slot.retireAndLatch())
        assertTrue(placeholder.isRetired)
        val late = AuthenticatedConnection(placeholderSocket(), 2)
        assertFalse(slot.install(late), "a late activation cannot authenticate a latched lifetime")
        assertTrue(late.isRetired, "and is retired, so nothing can write under it")
        assertNull(slot.current)
        assertNull(slot.retireAndLatch(), "retirement hands a record to exactly one caller")
        slot.reopen()
        val fresh = AuthenticatedConnection(placeholderSocket(), 3)
        assertTrue(slot.install(fresh), "a new listening lifetime may authenticate")
        assertEquals(fresh, slot.clear())
        assertNull(slot.clear())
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
        const val SETTLE_MS = 100L
        const val RACE_ROUNDS = 12

        /** Well inside the 1 s BYE deadline: nothing local may wait for the close that deadline brings. */
        const val RELEASE_BOUND_MS = 500L
        const val SHUTDOWN_BOUND_MS = 5_000L
        const val COOPERATIVE_BOUND_MS = 900L
        const val LADDER_SETTLE_MS = 3_000L
        const val UNUSED_PORT = 9
        const val VOICE_ID = "11111111111111111111111111111111"
        const val SDP = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\na=setup:actpass\r\n"
    }
}
