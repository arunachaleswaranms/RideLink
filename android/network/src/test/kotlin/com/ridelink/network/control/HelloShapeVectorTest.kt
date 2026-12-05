package com.ridelink.network.control

import com.ridelink.core.model.ConnTiebreak
import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SessionId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.protocol.DecodeResult
import com.ridelink.core.protocol.EnvelopeCodec
import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.security.PinDecision
import com.ridelink.core.security.TrustedPeer
import com.ridelink.network.testutil.Vectors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * SEC-008 (ADR-012 Amendment A9, PROTOCOL §4.1): **HELLO carries no device metadata**, and a HELLO
 * from an earlier v1 build that still does is decided exactly as one that does not. Replays
 * `protocol/vectors/hello/` — the same file `RideLinkPlatformTests.HelloShapeVectorTests` replays — through
 * the **production** [ControlMessages.hello] and the **production** [ControlHandshake]: the initiator's
 * HELLO and the acceptor's HELLO_ACK are read off a real loopback socket, and every incoming verdict is
 * the real acceptor's. Nothing here re-implements a parse.
 *
 * The socket is plaintext and the certificate facts come from [VectorSecurity], because what is under
 * test is the HELLO layer above TLS — the pin decision's inputs (presented SPKI, validity) are exactly
 * what [ChannelSecurity] hands it in production. Real-TLS pairing, trusted reconnect, explicit pairing
 * mode and revocation run the same production builder in their own suites.
 */
class HelloShapeVectorTest {
    private val document = Vectors.load("hello/hello_vectors.json").jsonObject
    private val fields = document["fields"]!!.jsonObject
    private val helloFields = fields.strings("hello_payload")
    private val ackFields = fields.strings("hello_ack_payload")
    private val removed = fields.strings("removed_from_hello")
    private val acceptor = document["acceptor"]!!.jsonObject

    @Test
    fun `the HELLO builder produces exactly the vector's payload for fixed inputs`() {
        for (row in document["outgoing"]!!.jsonArray.map { it.jsonObject }) {
            val input = row["input"]!!.jsonObject
            val envelope =
                ControlMessages.hello(
                    localPeerId = PeerId(input.text("peer_id")),
                    sessionId = SessionId(input.text("session_id_proposal")),
                    seq = 1,
                    sentAtMonoUs = 1,
                    sessionIdProposal = SessionId(input.text("session_id_proposal")),
                    connTiebreak = ConnTiebreak(input.text("conn_tiebreak")),
                    identitySpkiSha256 = SpkiHash(input.text("identity_spki_sha256")),
                )
            assertEquals(row["expected_payload"]!!.jsonObject, envelope.payload, row.text("name"))
            assertEquals(helloFields, envelope.payload.keys.sorted(), row.text("name"))
        }
    }

    @Test
    fun `the production initiator writes a HELLO with exactly the vector's fields and none of the removed ones`() =
        runBlocking {
            val initiator = document["outgoing"]!!.jsonArray[0].jsonObject["input"]!!.jsonObject
            val local =
                LocalHandshakeIdentity(
                    displayName = "OnePlus CPH2721",
                    platform = "android",
                    connTiebreak = ConnTiebreak(initiator.text("conn_tiebreak")),
                    identitySpkiSha256 = SpkiHash(initiator.text("identity_spki_sha256")),
                )
            loopback(sutIsInitiator = true, presented = SpkiHash(acceptor.text("identity_spki_sha256"))) { sut, peer ->
                val outcome =
                    async {
                        ControlHandshake.performAsInitiator(
                            sut,
                            PeerId(initiator.text("peer_id")),
                            SeqCounter(),
                            { 1L },
                            local,
                            InMemoryTrustedPeerStore(),
                        )
                    }
                val hello = assertIs<FrameReadResult.Frame>(peer.readFrame()).envelope
                peer.close()
                assertIs<HandshakeOutcome.ConnectionClosed>(outcome.await())

                assertEquals("HELLO", hello.type)
                val payload = hello.payload
                assertEquals(helloFields, payload.keys.sorted(), "the HELLO field set")
                for (key in removed) assertFalse(key in payload, "HELLO still discloses $key")
                // The display name the composition root supplies is for PAIR_REQUEST only (PROTOCOL §4.5).
                assertFalse(payload.values.any { it == JsonPrimitive("OnePlus CPH2721") }, "the device name reached HELLO")
                assertEquals(initiator.text("peer_id"), payload.text("peer_id"))
                assertEquals(initiator.text("conn_tiebreak"), payload.text("conn_tiebreak"))
                assertEquals(initiator.text("identity_spki_sha256"), payload.text("identity_spki_sha256"))
                assertEquals(listOf(JsonPrimitive(1)), payload["protocol_versions"]!!.jsonArray.toList())
                assertEquals(hello.sessionId, payload.text("session_id_proposal"))
            }
        }

    @Test
    fun `every incoming HELLO gets the vector's verdict from the production acceptor, metadata or not`() =
        runBlocking {
            val rows = document["incoming"]!!.jsonArray.map { it.jsonObject }
            assertTrue(rows.size >= 20, "premise: the incoming table is present")
            for (row in rows) assertIncoming(row)
        }

    private suspend fun assertIncoming(row: JsonObject) {
        val name = row.text("name")
        val payload = row["payload"]!!.jsonObject
        val expected = row["expected"]!!.jsonObject
        val presented = SpkiHash(row.text("presented_spki"))
        val stored = (row["stored_pin"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val trust =
            InMemoryTrustedPeerStore(
                listOfNotNull(
                    stored?.let {
                        TrustedPeer(PeerId(payload.text("peer_id")), SpkiHash(it), "peer", 1, 1)
                    },
                ),
            )
        val local =
            LocalHandshakeIdentity(
                displayName = "acceptor",
                platform = "android",
                connTiebreak = ConnTiebreak(acceptor.text("conn_tiebreak")),
                identitySpkiSha256 = SpkiHash(acceptor.text("identity_spki_sha256")),
            )
        loopback(sutIsInitiator = false, presented = presented) { sut, peer ->
            val outcome =
                async {
                    ControlHandshake.performAsAcceptor(sut, PeerId(acceptor.text("peer_id")), SeqCounter(), { 1L }, local, trust)
                }
            peer.writeFrame(helloEnvelope(payload))
            val ackSent = expected["hello_ack_sent"]!!.jsonPrimitive.content.toBooleanStrict()
            if (ackSent) {
                val ack = assertIs<FrameReadResult.Frame>(peer.readFrame(), "$name: HELLO_ACK").envelope
                assertEquals("HELLO_ACK", ack.type, name)
                assertEquals(ackFields, ack.payload.keys.sorted(), "$name: HELLO_ACK field set")
                assertEquals(expected["hello_ack"]!!.jsonObject, ack.payload, "$name: HELLO_ACK payload")
            }
            val result = outcome.await()
            when (expected.text("outcome")) {
                "success" -> {
                    val success = assertIs<HandshakeOutcome.Success>(result, name)
                    assertEquals(expected.text("remote_peer_id"), success.remotePeerId.value, name)
                    assertEquals(expected.text("remote_conn_tiebreak"), success.remoteConnTiebreak.value, name)
                    assertEquals(expected.text("session_id"), success.sessionId.value, name)
                    assertEquals(presented, success.peerIdentitySpkiSha256, name)
                    val decision =
                        when (success.pinDecision) {
                            PinDecision.Trusted -> "trusted"
                            PinDecision.PairingRequired -> "pairing_required"
                            is PinDecision.Refused -> fail("$name: a Success never carries a refusal")
                        }
                    assertEquals(expected.text("pin_decision"), decision, name)
                }
                "rejected" -> {
                    val rejected = assertIs<HandshakeOutcome.Rejected>(result, name)
                    assertEquals(expected.text("error_code"), rejected.errorCode, name)
                }
                else -> fail("$name: unknown outcome")
            }
            if (!ackSent) {
                // Nothing was written back: the next read sees the acceptor's side close, not a frame.
                sut.close()
                assertIs<FrameReadResult.ConnectionClosed>(peer.readFrame(), "$name: no HELLO_ACK for a malformed HELLO")
            }
        }
    }

    private fun helloEnvelope(payload: JsonObject) =
        when (
            val decoded =
                EnvelopeCodec.decode(
                    buildJsonObject {
                        put("v", 1)
                        put("type", "HELLO")
                        put("session_id", "01J9Z4M0Q7XK2V8R3T6Y1N5B")
                        put("sender_id", "b7c1e0d9a4f28356")
                        put("msg_id", "01J9Z4M128H3PQ4R5S6T7U8V9W")
                        put("seq", 1)
                        put("sent_at_mono_us", 1)
                        put("payload", payload)
                    }.toString(),
                )
        ) {
            is DecodeResult.Success -> decoded.envelope
            is DecodeResult.Failure -> fail("the vector's HELLO must be a well-formed envelope: ${decoded.errorCode}")
        }

    /** A real loopback TCP pair: the side under test carries [VectorSecurity]; the scripted peer carries none. */
    private suspend fun loopback(
        sutIsInitiator: Boolean,
        presented: SpkiHash,
        block: suspend CoroutineScope.(sut: ControlSocket, peer: ControlSocket) -> Unit,
    ) {
        val loopbackAddress = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopbackAddress).use { server ->
            val dialled = Socket(loopbackAddress, server.localPort)
            val accepted = server.accept()
            val (sutRaw, peerRaw) = if (sutIsInitiator) dialled to accepted else accepted to dialled
            val sut = ControlSocket(sutRaw, sutIsInitiator, Dispatchers.IO, security = VectorSecurity(presented))
            val peer = ControlSocket(peerRaw, !sutIsInitiator, Dispatchers.IO, security = null)
            try {
                withTimeout(TIMEOUT_MS) { coroutineScope { block(sut, peer) } }
            } finally {
                sut.close()
                peer.close()
            }
        }
    }

    /** The two certificate facts PROTOCOL §4.1's pin decision reads, as a vector row states them. */
    private class VectorSecurity(
        override val peerIdentitySpkiSha256: SpkiHash,
    ) : ChannelSecurity {
        override val peerCertificateStructurallyValid: Boolean = true
        override val negotiatedCipherSuite: String = "VECTOR"

        override fun deriveSas6(): String? = null
    }

    private fun JsonObject.text(key: String): String = (this[key] as JsonPrimitive).content

    private fun JsonObject.strings(key: String): List<String> = this[key]!!.jsonArray.map { it.jsonPrimitive.content }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
