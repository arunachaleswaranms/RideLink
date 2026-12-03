package com.ridelink.network.control

import com.ridelink.network.control.HostileHosts.PEER_HOST
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * SEC-003 (ADR-030 §4, ADR-015 Amendment A3): the duplicate-connection arbiter held **one** inbound
 * and **one** outbound candidate for the whole listener, not per peer. So two connections from two
 * different hosts were resolved against each other as "duplicates", a second inbound candidate
 * silently overwrote the first — whose socket was then never promoted and never closed — and the
 * sockets still in their `HELLO` exchange were invisible to shutdown. Real TLS 1.3 throughout.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConnectionArbitrationTest {
    private val clock = AtomicLong(1_000_000L)
    private val monotonicNowUs: () -> Long = { clock.addAndGet(1_000) }

    private suspend fun hello(
        peer: TestPeer,
        port: Int,
        host: String = PEER_HOST,
    ): ControlSocket {
        val socket = peer.channel().connect(host, port)
        val outcome = ControlHandshake.performAsInitiator(socket, peer.peerId, SeqCounter(), monotonicNowUs, peer.local, peer.trustedPeers)
        assertIs<HandshakeOutcome.Success>(outcome)
        return socket
    }

    private suspend fun awaitSeen(
        seen: List<String>,
        boundMs: Long = BOUND_MS,
        predicate: (String) -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + boundMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (synchronized(seen) { seen.any(predicate) }) return true
            delay(POLL_MS)
        }
        return false
    }

    @Test
    fun `two inbound connections from the same peer inside the grace period - one survives and the other is closed`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)

                val sockets = List(2) { scope.async { hello(peer, port) } }.awaitAll()
                val seen = List(2) { Collections.synchronizedList(mutableListOf<String>()) }
                sockets.forEachIndexed { i, s -> HostileHosts.answerPings(s, peer, scope, seen[i], monotonicNowUs) }

                withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
                // The survivor's wait necessarily runs to its bound, so it is short.
                val closed =
                    seen
                        .map { s ->
                            scope.async { awaitSeen(s, SURVIVOR_BOUND_MS) { it == HostileHosts.CLOSED || it == "BYE" } }
                        }.awaitAll()
                val pinged = seen.map { s -> synchronized(s) { s.contains("PING") } }
                assertEquals(1, closed.count { it }, "exactly one of the two connections must be closed (closed=$closed, seen=$seen)")
                assertTrue(pinged.zip(closed).any { (p, c) -> p && !c }, "the other must be the live session (seen=$seen)")

                sockets.forEach { it.close() }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a stranger arriving inside the trusted peer's grace period is never resolved against it`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)

                val both =
                    listOf(
                        scope.async { hello(peer, port) },
                        scope.async { hello(stranger, port, HostileHosts.ATTACKER_HOST) },
                    ).awaitAll()
                val seen = List(2) { Collections.synchronizedList(mutableListOf<String>()) }
                HostileHosts.answerPings(both[0], peer, scope, seen[0], monotonicNowUs)
                HostileHosts.answerPings(both[1], stranger, scope, seen[1], monotonicNowUs)

                withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
                assertEquals(peer.peerId.toString(), sut.diagnostics.value.remotePeerId)
                assertTrue(awaitSeen(seen[1]) { it == HostileHosts.CLOSED }, "the stranger's connection was leaked: ${seen[1]}")
                assertTrue(
                    synchronized(seen[0]) { "BYE" !in seen[0] && HostileHosts.CLOSED !in seen[0] },
                    "the trusted peer was closed as a duplicate",
                )

                both.forEach { it.close() }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `shutdown closes a candidate that is still in its HELLO exchange`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)

                // TLS completes; HELLO never comes, so the SUT sits in its 6 s HELLO wait.
                val silent = stranger.channel().connect(HostileHosts.ATTACKER_HOST, port)
                delay(SETTLE_MS)
                sut.shutdown()

                val read = scope.async { silent.readFrame() }
                assertEquals(
                    FrameReadResult.ConnectionClosed,
                    withTimeout(PROMPT_MS) { read.await() },
                    "shutdown left a HELLO-stage socket open",
                )
                silent.close()
            } finally {
                scope.cancel()
            }
        }

    private companion object {
        const val BOUND_MS = 8_000L
        const val SURVIVOR_BOUND_MS = 3_000L
        const val PROMPT_MS = 1_500L
        const val SETTLE_MS = 300L
        const val POLL_MS = 20L
    }
}
