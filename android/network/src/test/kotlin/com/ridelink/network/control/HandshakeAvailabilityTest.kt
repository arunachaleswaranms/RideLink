package com.ridelink.network.control

import com.ridelink.network.control.HostileHosts.ATTACKER_HOST
import com.ridelink.network.control.HostileHosts.PEER_HOST
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * SEC-004 (ADR-030 §1): the control listener ran each inbound TLS handshake **inside its accept
 * call**, one at a time, bounded only by a 5 s timeout *per read*. One host on the Wi-Fi that opened
 * a socket and then said nothing held the listener for 5 s per connection; one that sent a byte
 * every few seconds held it forever — and the real peer, behind it in the backlog, never got its
 * handshake answered. Real TLS 1.3 with real identities; the hostile host is the cheapest thing
 * anyone can do (a TCP connect, and a TLS record header followed by a trickle of bytes).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HandshakeAvailabilityTest {
    private val clock = AtomicLong(1_000_000L)
    private val monotonicNowUs: () -> Long = { clock.addAndGet(1_000) }

    private suspend fun ControlSessionManager.awaitConnected() =
        withTimeout(BOUND_MS) { diagnostics.first { it.controlState == ControlState.CONNECTED } }

    private suspend fun realPeerConnects(
        peer: TestPeer,
        port: Int,
    ): ControlSocket {
        val socket = peer.channel().connect(PEER_HOST, port)
        val outcome = ControlHandshake.performAsInitiator(socket, peer.peerId, SeqCounter(), monotonicNowUs, peer.local, peer.trustedPeers)
        assertIs<HandshakeOutcome.Success>(outcome)
        return socket
    }

    @Test
    fun `a TLS slow loris does not stop the listener serving the real peer`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)
                val loris = List(2) { HostileHosts.Dribbler(port, scope) }

                val real =
                    runCatching { realPeerConnects(peer, port) }.getOrElse {
                        throw AssertionError("the real peer was never served while a slow handshake held the listener", it)
                    }
                sut.awaitConnected()

                real.close()
                loris.forEach { it.close() }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `the whole TLS handshake has a deadline, not each read of it`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999")
                val sut = sutPeer.manager(scope, monotonicNowUs, channel = sutPeer.channel(handshakeDeadlineMs = SHORT_DEADLINE_MS))
                val port = sut.startListening(sutPeer.local)
                HostileHosts.Dribbler(port, scope, intervalMs = 200).use { loris ->
                    assertTrue(
                        HostileHosts.closedByPeerWithin(loris.socket, SHORT_DEADLINE_MS + BOUND_MS),
                        "a handshake that keeps sending one byte at a time was never ended",
                    )
                    assertTrue(loris.bytesSent.get() > 0, "the trickle actually ran, so every read was answered")
                }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `one remote address may hold two pending handshakes and no more, and the real peer is still served`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val sut = sutPeer.manager(scope, monotonicNowUs, channel = sutPeer.channel(handshakeDeadlineMs = LONG_DEADLINE_MS))
                val port = sut.startListening(sutPeer.local)

                val held = List(2) { HostileHosts.silentTcp(port, ATTACKER_HOST) }
                // Let the listener take both before the third arrives, so "which two" is not a race.
                kotlinx.coroutines.delay(SETTLE_MS)
                val third = HostileHosts.silentTcp(port, ATTACKER_HOST)
                assertTrue(
                    HostileHosts.closedByPeerWithin(third, PROMPT_MS),
                    "a third pending handshake from one address was held instead of refused",
                )
                held.forEach { assertFalse(HostileHosts.closedByPeerWithin(it, 50), "an admitted handshake was closed early") }

                val real = realPeerConnects(peer, port)
                sut.awaitConnected()

                real.close()
                (held + third).forEach { it.close() }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `shutdown closes connections that are still in their TLS handshake`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999")
                val sut = sutPeer.manager(scope, monotonicNowUs, channel = sutPeer.channel(handshakeDeadlineMs = LONG_DEADLINE_MS))
                val port = sut.startListening(sutPeer.local)
                val stalled = HostileHosts.silentTcp(port, ATTACKER_HOST)
                kotlinx.coroutines.delay(SETTLE_MS)

                sut.shutdown()
                assertTrue(
                    HostileHosts.closedByPeerWithin(stalled, PROMPT_MS),
                    "shutdown left a socket that was mid-handshake open",
                )
                stalled.close()
            } finally {
                scope.cancel()
            }
        }

    private companion object {
        const val SHORT_DEADLINE_MS = 1_000L
        const val LONG_DEADLINE_MS = 30_000L
        const val SETTLE_MS = 300L

        /** "Promptly": far below any deadline in play, far above a loopback round trip. */
        const val PROMPT_MS = 1_500L
        const val BOUND_MS = 8_000L
    }
}
