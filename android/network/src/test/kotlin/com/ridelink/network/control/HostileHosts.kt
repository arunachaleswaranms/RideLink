package com.ridelink.network.control

import com.ridelink.core.protocol.EnvelopeCodec
import com.ridelink.network.security.TestTlsSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * The cheap things any host on the same Wi-Fi can do to a RideLink listener (SEC-002…SEC-005),
 * written once so every regression in this module attacks the same way.
 *
 * **Addresses.** The real peer always dials from [PEER_HOST] (`127.0.0.1`) and the hostile host from
 * [ATTACKER_HOST] (`::1`). Both are loopback, but they are *different remote addresses* to the
 * listener, which is exactly the distinction ADR-030's per-address bounds rest on — on one address
 * the tests could not tell "the attacker filled its own quota" from "the attacker filled the
 * listener".
 */
object HostileHosts {
    const val PEER_HOST = "127.0.0.1"
    const val ATTACKER_HOST = "::1"

    /** A TCP connection that never sends a byte — a ClientHello that never comes. */
    suspend fun silentTcp(
        port: Int,
        host: String = ATTACKER_HOST,
    ): Socket =
        withContext(Dispatchers.IO) {
            Socket().apply { connect(InetSocketAddress(host, port), CONNECT_MS) }
        }

    /**
     * A TLS slow loris: a handshake-record header that promises 16 KiB, then one byte every
     * [intervalMs], forever. Every byte resets a per-read socket timeout, so only a deadline on the
     * *whole* handshake ends it.
     */
    class Dribbler(
        port: Int,
        scope: CoroutineScope,
        host: String = ATTACKER_HOST,
        intervalMs: Long = 300,
    ) : AutoCloseable {
        val socket: Socket = Socket().apply { connect(InetSocketAddress(host, port), CONNECT_MS) }
        val bytesSent = AtomicInteger(0)
        private val job: Job =
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val out = socket.getOutputStream()
                    out.write(byteArrayOf(0x16, 0x03, 0x01, 0x40, 0x00))
                    out.flush()
                    while (true) {
                        Thread.sleep(intervalMs)
                        out.write(0)
                        out.flush()
                        bytesSent.incrementAndGet()
                    }
                }
            }

        override fun close() {
            job.cancel()
            runCatching { socket.close() }
        }
    }

    /**
     * Whether the far end closed [socket] within [boundMs]. Bytes the far end sends first (a TLS
     * alert, a courtesy `ERROR`) are drained and ignored; only EOF or a reset counts as closed.
     */
    @Suppress("SwallowedException") // a timeout and a reset are the two answers, not failures
    suspend fun closedByPeerWithin(
        socket: Socket,
        boundMs: Long,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val deadline = System.nanoTime() + boundMs * 1_000_000
            val buffer = ByteArray(BUFFER)
            while (true) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMs <= 0) return@withContext false
                socket.soTimeout = remainingMs.toInt().coerceAtLeast(1)
                try {
                    if (socket.getInputStream().read(buffer) < 0) return@withContext true
                } catch (timeout: SocketTimeoutException) {
                    return@withContext false
                } catch (io: IOException) {
                    return@withContext true // reset by the far end
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

    /** One length-prefixed control frame whose body is not JSON at all. */
    fun malformedFrame(): ByteArray = framed("this is not json".toByteArray())

    /** One well-formed frame of a type reserved for an authenticated session. */
    fun authenticatedOnlyFrame(peer: TestPeer): ByteArray =
        framed(
            EnvelopeCodec.encode(
                com.ridelink.core.protocol.Envelope(
                    v = 1,
                    type = "MANIFEST_REQUEST",
                    sessionId = "n/a",
                    senderId = peer.peerId.value,
                    msgId = "01J9Z4M3RT8V2W5X7Y9Z1A3B5C",
                    seq = 1,
                    sentAtMonoUs = 1,
                    payload = kotlinx.serialization.json.JsonObject(emptyMap()),
                ),
            ),
        )

    private fun framed(body: ByteArray): ByteArray =
        ByteBuffer
            .allocate(4 + body.size)
            .putInt(body.size)
            .put(body)
            .array()

    /**
     * Dials the listener at [port] as [attacker] — a genuine TLS 1.3 endpoint with an identity the
     * listener has never seen — and completes `HELLO`, which is all an unknown peer needs to do to
     * be offered the six digits.
     */
    suspend fun helloAs(
        attacker: TestPeer,
        port: Int,
        host: String = ATTACKER_HOST,
        monotonicNowUs: () -> Long,
    ): Pair<ControlSocket, HandshakeOutcome> {
        val socket = attacker.channel().connect(host, port)
        val outcome =
            ControlHandshake.performAsInitiator(
                socket,
                attacker.peerId,
                SeqCounter(),
                monotonicNowUs,
                attacker.local,
                attacker.trustedPeers,
            )
        return socket to outcome
    }

    /**
     * Reads [socket] until it closes, answering every `PING` the way a live peer would, and records
     * every other frame type it sees. This is what lets a hostile host keep an otherwise-dead
     * connection past PROTOCOL §1's keepalive.
     */
    fun answerPings(
        socket: ControlSocket,
        peer: TestPeer,
        scope: CoroutineScope,
        seen: MutableList<String>,
        monotonicNowUs: () -> Long,
    ): Job =
        scope.launch(Dispatchers.IO) {
            val seq = SeqCounter()
            while (true) {
                when (val read = socket.readFrame()) {
                    is FrameReadResult.Frame -> {
                        val type = read.envelope.type
                        synchronized(seen) {
                            seen.add(
                                if (type ==
                                    "ERROR"
                                ) {
                                    "ERROR:" +
                                        read.envelope.payload["code"]
                                            .toString()
                                            .trim('"')
                                } else {
                                    type
                                },
                            )
                        }
                        if (type == "PING") {
                            val t1 =
                                read.envelope.payload["t1_mono_us"]
                                    .toString()
                                    .toLong()
                            runCatching {
                                socket.writeFrame(
                                    ControlMessages.pong(
                                        peer.peerId,
                                        com.ridelink.core.model
                                            .SessionId("n/a"),
                                        seq.nextSeq(),
                                        monotonicNowUs(),
                                        t1,
                                        t1 + 1,
                                        t1 + 2,
                                    ),
                                )
                            }
                        }
                    }
                    FrameReadResult.ConnectionClosed -> {
                        synchronized(seen) { seen.add(CLOSED) }
                        return@launch
                    }
                    else -> Unit
                }
            }
        }

    /** A peer whose trust store is empty and whom nobody trusts. */
    fun stranger(peerId: String = "7777777777777777"): TestPeer = TestSessions.unpairedPeer(peerId, "stranger")

    const val CLOSED = "<closed>"
    private const val CONNECT_MS = 2_000
    private const val BUFFER = 4_096

    @Suppress("unused")
    private val keepTestTlsSupportLinked = TestTlsSupport.NOW_EPOCH_SECONDS
}
