package com.ridelink.network.control

import com.ridelink.core.model.ConnTiebreak
import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SessionId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.security.PinDecision
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * SEC-003 (ADR-015 Amendment A3) at the arbiter itself: candidates are held and compared **per
 * remote identity**, and every candidate that enters [DuplicateConnectionArbiter.register] leaves by
 * exactly one route that closes or promotes it. The session-level proofs over real TLS are in
 * `ConnectionArbitrationTest`; this pins the table those rest on, including the rare tie branch
 * that a live test cannot reach (it needs two equal 128-bit values).
 */
class DuplicateConnectionArbiterTest {
    private val server = ServerSocket(0)
    private val opened = mutableListOf<Socket>()

    @AfterEach
    fun closeAll() {
        opened.forEach { runCatching { it.close() } }
        server.close()
    }

    private fun socket(isInitiator: Boolean): ControlSocket {
        val client = Socket("127.0.0.1", server.localPort)
        opened += client
        opened += server.accept()
        return ControlSocket(client, isInitiator, Dispatchers.IO, security = null)
    }

    private fun candidate(
        peer: String,
        spki: String = peer,
        isInitiator: Boolean,
        remoteTiebreak: String = "0".repeat(32),
    ) = DuplicateConnectionArbiter.Candidate(
        socket(isInitiator),
        HandshakeOutcome.Success(
            remotePeerId = PeerId(peer),
            remoteConnTiebreak = ConnTiebreak(remoteTiebreak),
            sessionId = SessionId("s"),
            leaderPeerId = PeerId(peer),
            peerIdentitySpkiSha256 = SpkiHash.parse("sha256:" + spki.repeat(4))!!,
            pinDecision = PinDecision.Trusted,
        ),
    )

    private val local = PeerId("9999999999999999")

    @Test
    fun `connections from two different peers are never resolved against each other`() {
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak("f".repeat(32)))
        val outboundToC = candidate("cccccccccccccccc", isInitiator = true)
        val inboundFromB = candidate("bbbbbbbbbbbbbbbb", isInitiator = false)
        assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(arbiter.register(outboundToC))
        assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(
            arbiter.register(inboundFromB),
            "an inbound connection from B was resolved against an outbound one to C",
        )
        assertSame(outboundToC, arbiter.finalizeIfStillLone(outboundToC))
        assertSame(inboundFromB, arbiter.finalizeIfStillLone(inboundFromB))
    }

    @Test
    fun `the same peer_id with a different certificate is a different identity`() {
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak("f".repeat(32)))
        assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(
            arbiter.register(candidate("bbbbbbbbbbbbbbbb", "1111111111111111", isInitiator = true)),
        )
        assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(
            arbiter.register(candidate("bbbbbbbbbbbbbbbb", "2222222222222222", isInitiator = false)),
        )
    }

    @Test
    fun `a newer candidate in the same direction displaces the older, which is handed back to close`() {
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak("f".repeat(32)))
        val first = candidate("bbbbbbbbbbbbbbbb", isInitiator = false)
        val second = candidate("bbbbbbbbbbbbbbbb", isInitiator = false)
        arbiter.register(first)
        val result = assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(arbiter.register(second))
        assertSame(first, result.displaced, "the first candidate was overwritten without being handed back")
        assertNull(arbiter.finalizeIfStillLone(first), "a displaced candidate must not also be promoted")
        assertSame(second, arbiter.finalizeIfStillLone(second))
    }

    @Test
    fun `a resolved pair leaves nothing held, so a later connection starts afresh`() {
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak("f".repeat(32)))
        val outbound = candidate("bbbbbbbbbbbbbbbb", isInitiator = true)
        val inbound = candidate("bbbbbbbbbbbbbbbb", isInitiator = false)
        arbiter.register(outbound)
        val resolved = assertIs<DuplicateConnectionArbiter.Result.Survivor>(arbiter.register(inbound))
        assertEquals(setOf(outbound, inbound), setOfNotNull(resolved.winner, resolved.loser))
        assertEquals(0, arbiter.heldCount)
        assertNull(arbiter.finalizeIfStillLone(outbound), "a resolved candidate must not be promoted a second time")
        assertIs<DuplicateConnectionArbiter.Result.AwaitingRival>(arbiter.register(candidate("bbbbbbbbbbbbbbbb", isInitiator = false)))
    }

    @Test
    fun `a tie closes both sockets, not only the caller's`() {
        val tiebreak = "a".repeat(32)
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak(tiebreak))
        val outbound = candidate("bbbbbbbbbbbbbbbb", isInitiator = true, remoteTiebreak = tiebreak)
        val inbound = candidate("bbbbbbbbbbbbbbbb", isInitiator = false, remoteTiebreak = tiebreak)
        arbiter.register(outbound)
        val tie = assertIs<DuplicateConnectionArbiter.Result.TieRetry>(arbiter.register(inbound))
        assertEquals(setOf(outbound, inbound), tie.toClose.toSet(), "the rival's socket was left open")
        assertTrue(arbiter.connTiebreak.value != tiebreak, "the tie regenerates conn_tiebreak")
        assertEquals(0, arbiter.heldCount)
    }

    @Test
    fun `at most the bounded number of identities is held`() {
        val arbiter = DuplicateConnectionArbiter(local, ConnTiebreak("f".repeat(32)), maxHeldPeers = 2)
        arbiter.register(candidate("1111111111111111", isInitiator = false))
        arbiter.register(candidate("2222222222222222", isInitiator = false))
        val third = candidate("3333333333333333", isInitiator = false)
        assertSame(third, assertIs<DuplicateConnectionArbiter.Result.Refused>(arbiter.register(third)).candidate)
        assertEquals(2, arbiter.drainAll().size)
        assertEquals(0, arbiter.heldCount)
    }
}
