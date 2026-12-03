package com.ridelink.network.control

import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Timeout
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 158 (b), ADR-031 §2: **ending a session never waits on the peer's reads.**
 *
 * A trusted phone, real TLS 1.3 and its real identity key, completes `HELLO` and then neither reads nor
 * writes — Phase 5A probe B1's peer. A session-owned coroutine writes `VOICE_STATE` through the real
 * voice relay until its send stops returning, which is only possible once the kernel buffers in both
 * directions are full: it is then parked inside a blocking socket write that no cancellation can
 * interrupt. That state is detected, not assumed.
 *
 * Before ADR-031 the only thing that could release that writer was the socket close at the end of
 * `shutdown()`'s 1 s courtesy `BYE` — so `SessionCoordinator`, which joined the session runtime
 * **before** calling `shutdown()`, never got that far (probe B1: `cancelAndJoin` still blocked after
 * 5 s). Now retiring the session's authority, the first thing End Session does, abandons the write.
 *
 * Deliberately written against APIs that existed before the fix (`shutdown`, the relay, the events), so
 * it can be — and was — run against the unmodified sources to show it detects the defect.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StalledPeerTerminationTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    private class Live(
        val sut: ControlSessionManager,
        val generation: Long,
        val events: MutableList<ControlEvent>,
        val peerSocket: ControlSocket,
        val sutSocket: ControlSocket,
    ) {
        fun losses(): List<ControlEvent.LinkLost> = synchronized(events) { events.filterIsInstance<ControlEvent.LinkLost>() }
    }

    private fun scenario(block: suspend (CoroutineScope, MutableList<Throwable>) -> Unit) =
        runBlocking {
            val uncaught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.add(t) })
            try {
                block(scope, uncaught)
            } finally {
                scope.cancel()
            }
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
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { sut.events.collect { events.add(it) } }
        val port = sut.startListening(sutPeer.local)
        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
        return Live(sut, assertNotNull(sut.liveAuthenticatedGeneration), events, socket, assertNotNull(sut.activeSocket))
    }

    /**
     * A session-owned writer, on its own job, sending through the real voice relay until one send has not
     * returned for [STALL_MS]: it is then inside a blocking write the peer will never drain.
     */
    private suspend fun stalledWriter(live: Live): Pair<kotlinx.coroutines.Job, AtomicInteger> {
        val runtimeJob = SupervisorJob()
        val runtime = CoroutineScope(Dispatchers.IO + runtimeJob)
        val lastReturnNs = AtomicLong(System.nanoTime())
        val sends = AtomicInteger()
        val signal = VoiceSignal.State(null, VoiceWireState.IDLE, false, VoiceMode.PTT)
        runtime.launch {
            while (isActive) {
                val ok = live.sut.voice.send(signal, live.generation)
                sends.incrementAndGet()
                lastReturnNs.set(System.nanoTime())
                if (!ok) break
            }
        }
        withTimeout(WEDGE_BOUND_MS) { while ((System.nanoTime() - lastReturnNs.get()) / 1_000_000 < STALL_MS) delay(POLL_MS) }
        return runtimeJob to sends
    }

    @Test
    fun `End Session releases a session coroutine parked in a stalled relay write before the BYE deadline, then closes the socket`(): Unit =
        scenario { scope, uncaught ->
            val live = silentPeer(scope)
            try {
                val (runtimeJob, sends) = stalledWriter(live)
                assertEquals(0, live.losses().size, "the scenario needs a live session")

                val startedNs = System.nanoTime()
                val shutdown = scope.async { live.sut.shutdown() }

                // Authority goes first, and it is what releases the parked writer: the join completes while
                // the courtesy BYE — stuck behind the same unread bytes — is still inside its 1 s deadline.
                val joined = withTimeoutOrNull(RELEASE_BOUND_MS) { runtimeJob.cancelAndJoin() }
                val releasedAfterMs = (System.nanoTime() - startedNs) / 1_000_000
                assertNotNull(
                    joined,
                    "a session coroutine parked in a relay write was still blocked ${RELEASE_BOUND_MS}ms after End Session",
                )
                assertNull(live.sut.liveAuthenticatedGeneration, "no authenticated generation survives End Session")

                withTimeout(SHUTDOWN_BOUND_MS) { shutdown.await() }
                val shutdownAfterMs = (System.nanoTime() - startedNs) / 1_000_000
                assertTrue(live.sutSocket.isClosed, "the transport is closed when shutdown returns")
                println(
                    "P141-ANDROID stalled relay writer (after ${sends.get()} sends): released after ${releasedAfterMs}ms, " +
                        "shutdown (BYE deadline + close) returned after ${shutdownAfterMs}ms",
                )
                assertEquals(ControlState.ENDED, live.sut.diagnostics.value.controlState)
            } finally {
                live.peerSocket.close()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    @Test
    fun `End Session announces the boundary transfers and playback retire on, naming the generation it ended`(): Unit =
        scenario { scope, uncaught ->
            val live = silentPeer(scope)
            try {
                val (runtimeJob, _) = stalledWriter(live)
                val startedNs = System.nanoTime()
                val shutdown = scope.async { live.sut.shutdown() }
                withTimeout(RELEASE_BOUND_MS) { while (live.losses().isEmpty()) delay(5) }
                val announcedAfterMs = (System.nanoTime() - startedNs) / 1_000_000
                val lost = live.losses().single()
                assertEquals(LinkLossReason.USER_ENDED, lost.reason, "a deliberate local end, never a blip to reconnect")
                assertEquals(live.generation, lost.retiredAuthGeneration, "the boundary names the session it retired")
                println("P141-ANDROID End Session boundary (transfer/playback retirement signal) after ${announcedAfterMs}ms")
                withTimeout(SHUTDOWN_BOUND_MS) { shutdown.await() }
                runtimeJob.cancelAndJoin()
                assertEquals(1, live.losses().size, "exactly one boundary for one ended session")
            } finally {
                live.peerSocket.close()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    private companion object {
        const val BOUND_MS = 10_000L
        const val WEDGE_BOUND_MS = 30_000L
        const val STALL_MS = 1_000L
        const val POLL_MS = 50L

        /** Well inside the 1 s BYE deadline: release must not wait for the close that deadline brings. */
        const val RELEASE_BOUND_MS = 500L

        /** The 1 s BYE deadline, plus room for a loaded runner. */
        const val SHUTDOWN_BOUND_MS = 5_000L
    }
}
