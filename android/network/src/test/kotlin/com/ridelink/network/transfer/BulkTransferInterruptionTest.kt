package com.ridelink.network.transfer

import com.ridelink.core.model.TransferId
import com.ridelink.network.security.TestTlsSupport
import com.ridelink.network.security.TlsControlChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SEC-005 (ADR-030 §5, ADR-023 Amendment A7): a provider's `serve` accepted **exactly one** bulk
 * connection. Whatever reached the listener first decided the transfer, so any host that could see
 * the port — or just scanned for it — ended a legitimate transfer by connecting with anything at
 * all: bytes that are not TLS, a TLS certificate that is not the peer's, or (from the peer itself) a
 * stale connection with the wrong token. Now the listener keeps accepting until the authorised
 * connection arrives or the token's own deadline passes, and SPKI, the single-use token and the
 * chunk checks are exactly as strict as before.
 *
 * Every `@Test` is `(): Unit =` for the reason `BulkTransportManagerTest` gives.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BulkTransferInterruptionTest {
    private val alice = TestTlsSupport.freshIdentity() // the provider
    private val bob = TestTlsSupport.freshIdentity() // the authorised requester
    private val mallory = TestTlsSupport.freshIdentity() // anyone else on the Wi-Fi

    private fun channel(identity: TestTlsSupport.TestIdentity) =
        TlsControlChannel(identity.identity, Dispatchers.IO, TestTlsSupport.ConscryptTlsProvider, SecureRandom())

    private fun manager(
        identity: TestTlsSupport.TestIdentity,
        acceptDeadlineMs: Long = 20_000L,
        tokenReadDeadlineMs: Long = 1_000L,
    ) = BulkTransportManager(
        channel = channel(identity),
        monotonicNowUs = { System.nanoTime() / 1000 },
        acceptDeadlineMs = acceptDeadlineMs,
        tokenReadDeadlineMs = tokenReadDeadlineMs,
    )

    private fun chunks(vararg data: ByteArray): ChunkSource {
        val index = AtomicLong(0)
        return ChunkSource {
            val i = index.getAndIncrement().toInt()
            if (i >= data.size) null else data[i]
        }
    }

    private suspend fun BulkTransportManager.fetchInto(
        transferId: TransferId,
        port: Int,
        token: String,
        received: MutableList<ByteArray>,
        expectedProviderSpki: TestTlsSupport.TestIdentity = alice,
    ): BulkFetchOutcome =
        fetch(transferId, "127.0.0.1", port, token, expectedProviderSpki.identity.identitySpkiSha256, 1) { _, bytes -> received.add(bytes) }

    /** Serves one 64-byte chunk to bob after [interference] has had its go at the listener. */
    private fun servesBobDespite(interference: suspend (port: Int, token: String, transferId: TransferId) -> Unit): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val port = server.ensureListening()
                val transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6A")
                val token = server.issueToken(transferId, 1L)
                val payload = ByteArray(64) { it.toByte() }
                coroutineScope {
                    val serving =
                        async(Dispatchers.IO) { server.serve(transferId, bob.identity.identitySpkiSha256, { 1L }, 1L, chunks(payload)) }
                    interference(port, token, transferId)
                    val received = mutableListOf<ByteArray>()
                    val fetched = withTimeout(BOUND_MS) { client.fetchInto(transferId, port, token, received) }
                    assertEquals(BulkFetchOutcome.OK, fetched, "the authorised transfer did not survive the interference")
                    assertEquals(BulkServeOutcome.OK, withTimeout(BOUND_MS) { serving.await() })
                    assertTrue(received.single().contentEquals(payload))
                }
            } finally {
                server.close()
                client.close()
            }
        }

    @Test
    fun `a connection that is not TLS at all does not end a pending transfer`(): Unit =
        servesBobDespite { port, _, _ ->
            withContext(Dispatchers.IO) {
                Socket().use { junk ->
                    junk.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                    junk.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
                    junk.soTimeout = 3_000
                    runCatching { while (junk.getInputStream().read() != -1) Unit }
                }
            }
        }

    @Test
    fun `a connection with somebody else's certificate does not end a pending transfer`(): Unit =
        servesBobDespite { port, token, transferId ->
            val intruder = manager(mallory)
            try {
                val outcome = withTimeout(BOUND_MS) { intruder.fetchInto(transferId, port, token, mutableListOf()) }
                assertTrue(outcome != BulkFetchOutcome.OK, "mallory must never be served")
            } finally {
                intruder.close()
            }
        }

    @Test
    fun `a wrong token from the right peer does not end the transfer, and the real token stays single-use`(): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val port = server.ensureListening()
                val transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6B")
                val token = server.issueToken(transferId, 1L)
                coroutineScope {
                    val serving =
                        async(
                            Dispatchers.IO,
                        ) { server.serve(transferId, bob.identity.identitySpkiSha256, { 1L }, 1L, chunks(ByteArray(8))) }
                    val stale = withTimeout(BOUND_MS) { client.fetchInto(transferId, port, "cd".repeat(32), mutableListOf()) }
                    assertTrue(stale != BulkFetchOutcome.OK)
                    assertEquals(BulkFetchOutcome.OK, withTimeout(BOUND_MS) { client.fetchInto(transferId, port, token, mutableListOf()) })
                    assertEquals(BulkServeOutcome.OK, withTimeout(BOUND_MS) { serving.await() })
                }
                // Consumed: a second serve for the same transfer can no longer authorise anything.
                coroutineScope {
                    val again =
                        async(
                            Dispatchers.IO,
                        ) { server.serve(transferId, bob.identity.identitySpkiSha256, { 1L }, 1L, chunks(ByteArray(8))) }
                    val replay = withTimeout(BOUND_MS) { client.fetchInto(transferId, port, token, mutableListOf()) }
                    assertTrue(replay != BulkFetchOutcome.OK, "a consumed token authorised a second transfer")
                    assertEquals(BulkServeOutcome.NOT_AUTHORIZED, withTimeout(BOUND_MS) { again.await() })
                }
            } finally {
                server.close()
                client.close()
            }
        }

    @Test
    fun `a connection that passes SPKI and never presents a token cannot hold the transfer`(): Unit =
        servesBobDespite { port, _, _ ->
            // bob's identity, so SPKI passes — and then nothing: a stale connection that never speaks.
            val silent = channel(bob).connect("127.0.0.1", port)
            delay(1_500)
            silent.close()
        }

    @Test
    fun `serve still ends at its deadline when only bad connections arrive`(): Unit =
        runBlocking {
            val server = manager(alice, acceptDeadlineMs = 1_500L)
            val intruder = manager(mallory)
            try {
                val port = server.ensureListening()
                val transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6C")
                val token = server.issueToken(transferId, 1L)
                coroutineScope {
                    val serving =
                        async(
                            Dispatchers.IO,
                        ) { server.serve(transferId, bob.identity.identitySpkiSha256, { 1L }, 1L, chunks(ByteArray(8))) }
                    withTimeout(BOUND_MS) { intruder.fetchInto(transferId, port, token, mutableListOf()) }
                    val started = System.nanoTime()
                    val outcome = withTimeout(BOUND_MS) { serving.await() }
                    assertTrue(outcome != BulkServeOutcome.OK)
                    assertTrue((System.nanoTime() - started) / 1_000_000 < BOUND_MS)
                }
            } finally {
                server.close()
                intruder.close()
            }
        }

    private companion object {
        const val BOUND_MS = 10_000L
    }
}
