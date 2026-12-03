package com.ridelink.network.transfer

import com.ridelink.core.model.TransferId
import com.ridelink.core.transfer.TransferByteBudget
import com.ridelink.network.security.TestTlsSupport
import com.ridelink.network.security.TlsControlChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Phase 4A P4 (SEC-012, ADR-023 Amendment A8) at the transport seam, over real loopback TCP with real
 * TLS 1.3 bulk connections — the Android mirror of iOS's `TransferByteBudgetTests`, which this module
 * lacked. Until now the requester's refusal path (`ChunkRefusedException` caught inside
 * [BulkTransportManager.fetch]) had run only inside a fake that re-implements that catch; had the real
 * catch regressed, one byte past `size_bytes` from a peer would have escaped `fetch` as an exception.
 *
 * The sink here is a real file, the way the coordinator's is (`CacheStorage`'s `.part`): `chunk_count`
 * alone lets a provider send up to 64 KiB − 1 more than `size_bytes`, and [ByteBudgetChunkSink] must stop
 * every one of those bytes before it reaches the disk. Deleting the `.part` after a refusal is the
 * coordinator's, and is `SharedLibraryResourceLimitsTest`'s to prove.
 *
 * Every `@Test` is `(): Unit =` on purpose: see [BulkTransportManagerTest]'s KDoc.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TransferByteBudgetTest {
    private val alice = TestTlsSupport.freshIdentity()
    private val bob = TestTlsSupport.freshIdentity()
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun manager(identity: TestTlsSupport.TestIdentity) =
        BulkTransportManager(
            channel =
                TlsControlChannel(
                    identity = identity.identity,
                    ioDispatcher = Dispatchers.IO,
                    provider = TestTlsSupport.ConscryptTlsProvider,
                    secureRandom = SecureRandom(),
                ),
            monotonicNowUs = { System.nanoTime() / 1000 },
        )

    /** A `.part` file written the way the coordinator's sink writes one: append, flush per chunk. */
    private class PartFileSink(
        val file: File,
        private val failAtChunk: Long? = null,
    ) : ChunkSink {
        val chunksWritten = AtomicLong()

        override suspend fun onChunk(
            index: Long,
            bytes: ByteArray,
        ) {
            if (failAtChunk == index) throw IOException("No space left on device")
            FileOutputStream(file, true).use { it.write(bytes) }
            chunksWritten.incrementAndGet()
        }
    }

    private fun partFile(): File {
        val dir = createTempDirectory("ridelink-p4-bytes").toFile()
        tempDirs.add(dir)
        return File(dir, "incoming.part")
    }

    private fun chunksOf(chunks: List<ByteArray>): ChunkSource {
        val next = AtomicLong(0)
        return ChunkSource { chunks.getOrNull(next.getAndIncrement().toInt()) }
    }

    private data class Outcomes(
        val fetch: BulkFetchOutcome,
        val serve: BulkServeOutcome,
    )

    private suspend fun transfer(
        server: BulkTransportManager,
        client: BulkTransportManager,
        transferId: TransferId,
        chunks: List<ByteArray>,
        declaredBytes: Long,
        sink: ChunkSink,
    ): Outcomes =
        coroutineScope {
            val port = server.ensureListening()
            val token = server.issueToken(transferId, GENERATION)
            val served =
                async(Dispatchers.IO) {
                    server.serve(transferId, bob.identity.identitySpkiSha256, { GENERATION }, chunks.size.toLong(), chunksOf(chunks))
                }
            val fetched =
                withTimeout(TIMEOUT_MS) {
                    client.fetch(
                        transferId,
                        "127.0.0.1",
                        port,
                        token,
                        alice.identity.identitySpkiSha256,
                        chunks.size.toLong(),
                        ByteBudgetChunkSink(TransferByteBudget(declaredBytes), sink),
                    )
                }
            Outcomes(fetched, withTimeout(TIMEOUT_MS) { served.await() })
        }

    @Test
    fun `exactly the declared bytes are accepted and reach the file`(): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val chunks = listOf(ByteArray(CHUNK) { 1 }, ByteArray(10) { 2 })
                val sink = PartFileSink(partFile())
                val outcomes = transfer(server, client, TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5C"), chunks, CHUNK + 10L, sink)
                assertEquals(BulkFetchOutcome.OK, outcomes.fetch)
                assertEquals(BulkServeOutcome.OK, outcomes.serve)
                assertContentEquals(chunks[0] + chunks[1], sink.file.readBytes())
            } finally {
                server.close()
                client.close()
            }
        }

    /**
     * `chunk_count` 2 is consistent with 65 546 declared bytes, but the provider fills its last chunk: 65 526
     * bytes past `size_bytes`. `fetch` returns a protocol error — it does not throw — and not one of those
     * bytes reaches the file. The same two managers then complete an honest transfer, so the refusal left
     * no slot, token or socket behind.
     */
    @Test
    fun `a chunk past the declared size never reaches the file, and the next transfer still succeeds`(): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val overLong = listOf(ByteArray(CHUNK) { 1 }, ByteArray(CHUNK) { 2 })
                val refusedSink = PartFileSink(partFile())
                val refused = transfer(server, client, TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5D"), overLong, CHUNK + 10L, refusedSink)
                assertEquals(BulkFetchOutcome.PROTOCOL_ERROR, refused.fetch)
                assertEquals(CHUNK.toLong(), refusedSink.file.length(), "only the bytes within size_bytes reached the .part")
                assertEquals(1L, refusedSink.chunksWritten.get())

                val honest = listOf(ByteArray(CHUNK) { 3 }, ByteArray(10) { 4 })
                val honestSink = PartFileSink(partFile())
                val next = transfer(server, client, TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5E"), honest, CHUNK + 10L, honestSink)
                assertEquals(BulkFetchOutcome.OK, next.fetch, "the refusal wedged the transport")
                assertEquals(BulkServeOutcome.OK, next.serve)
                assertContentEquals(honest[0] + honest[1], honestSink.file.readBytes())
            } finally {
                server.close()
                client.close()
            }
        }

    /**
     * A provider streaming far past what it declared — 64 full chunks against 65 546 bytes — is stopped at
     * the first refused chunk, and its own `serve` ends promptly once the requester has gone, instead of
     * staying parked in a write nobody will read.
     */
    @Test
    fun `a provider streaming far past the declared size is cut off at the first refused chunk`(): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val flood = List(64) { i -> ByteArray(CHUNK) { i.toByte() } }
                val sink = PartFileSink(partFile())
                val outcomes = transfer(server, client, TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5F"), flood, CHUNK + 10L, sink)
                assertEquals(BulkFetchOutcome.PROTOCOL_ERROR, outcomes.fetch)
                assertEquals(CHUNK.toLong(), sink.file.length())
                assertNotEquals(
                    BulkServeOutcome.NOT_AUTHORIZED,
                    outcomes.serve,
                    "the provider was authorised; it was the bytes that were refused",
                )
            } finally {
                server.close()
                client.close()
            }
        }

    @Test
    fun `a failed write ends the transfer at once as an IO error`(): Unit =
        runBlocking {
            val server = manager(alice)
            val client = manager(bob)
            try {
                val chunks = List(4) { i -> ByteArray(CHUNK) { i.toByte() } }
                val sink = PartFileSink(partFile(), failAtChunk = 1) // the disk fills on the second chunk
                val outcomes = transfer(server, client, TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5G"), chunks, 4L * CHUNK, sink)
                assertEquals(BulkFetchOutcome.IO_ERROR, outcomes.fetch)
                assertEquals(1L, sink.chunksWritten.get(), "nothing after the failed write was handed on")
            } finally {
                server.close()
                client.close()
            }
        }

    private companion object {
        const val CHUNK = 65_536
        const val GENERATION = 1L
        const val TIMEOUT_MS = 20_000L
    }
}
