package com.ridelink.app.library

import com.ridelink.core.manifest.ManifestEntry
import com.ridelink.core.manifest.ManifestKind
import com.ridelink.core.manifest.ManifestPaging
import com.ridelink.core.manifest.ManifestStagingLimits
import com.ridelink.core.model.ContentHash
import com.ridelink.core.model.ManifestId
import com.ridelink.core.model.QuickId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.model.TransferId
import com.ridelink.core.protocol.ManifestMessage
import com.ridelink.core.protocol.TransferMessage
import com.ridelink.core.transfer.TransferAdmission
import com.ridelink.core.transfer.TransferError
import com.ridelink.core.transfer.TransferStatus
import com.ridelink.data.library.LibraryRepository
import com.ridelink.data.transfer.CacheStorage
import com.ridelink.data.transfer.ManifestGenerator
import com.ridelink.data.transfer.TransferCacheRepository
import com.ridelink.network.control.ControlEvent
import com.ridelink.network.control.LinkLossReason
import com.ridelink.network.transfer.BulkFetchOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SEC-012 at the coordinator that owns manifest staging and the requester side of a transfer
 * (PROTOCOL §8.1 rule 6/11, §8.2, ADR-013 Amendment A1, ADR-023 Amendment A8). Deterministic:
 * [StandardTestDispatcher], virtual time, the narrow fakes in `TransferPorts.kt`, a real [CacheStorage]
 * in a temporary directory whose free space the test chooses.
 *
 * The mirror of the pure rules is in `RideLinkCoreTests`; the iOS coordinator lives in the app target,
 * which has no unit-test bundle, so this file is the coordinator-level evidence for both.
 */
class SharedLibraryResourceLimitsTest {
    private val payload = ByteArray(PAYLOAD_BYTES) { (it % 251).toByte() }
    private val hashX = ContentHash("sha256:" + sha256(payload))
    private val transferX = TransferId("01ARZ3NDEKTSV4RRFFQ69G5FAV")
    private val transferY = TransferId("01BXAZ3NDEKTSV4RRFFQ69G5FB")
    private val peerA = SpkiHash("sha256:" + "aa".repeat(32))
    private val tempDirs = mutableListOf<File>()
    private lateinit var cacheStorage: CacheStorage
    private var freeBytes: Long? = PLENTY

    @AfterTest
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun entry(
        hash: ContentHash = hashX,
        sizeBytes: Long = PAYLOAD_BYTES.toLong(),
        index: Int = 0,
    ) = ManifestEntry(
        contentHash = hash,
        quickId = QuickId("sha256:" + index.toString(16).padStart(64, '0')),
        workKey = "artist|title $index|200",
        title = "Title $index",
        artist = "Artist",
        album = "Album",
        durationMs = 200_000,
        codec = "mp3",
        bitrateKbps = 320,
        sizeBytes = sizeBytes,
        filename = "track-$index.mp3",
        hasArtwork = false,
    )

    private fun TestScope.newCoordinator(
        session: FakeTransferSessionPort,
        bulkTransport: FakeBulkTransportPort,
    ): Pair<SharedLibraryCoordinator, CoroutineScope> {
        val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + Job())
        val root = createTempDirectory("ridelink-sec012-test").toFile()
        tempDirs.add(root)
        cacheStorage = CacheStorage(root, dispatcher) { freeBytes }
        val coordinator =
            SharedLibraryCoordinator(
                scope = scope,
                monotonicNowUs = { 0L },
                manifestGenerator = ManifestGenerator(LibraryRepository(UnusedTrackDao())),
                cacheRepository = TransferCacheRepository(cacheStorage, InMemoryTransferCacheDao()),
                cacheStorage = cacheStorage,
                contentResolver = GatedContentResolver(),
                bulkTransport = bulkTransport,
                controlSessionManager = session,
                nextTransferId = listOf(transferX, transferY).iterator()::next,
                nextManifestId = { ManifestId(MANIFEST_ID) },
            )
        return coordinator to scope
    }

    private fun offer(
        session: FakeTransferSessionPort,
        sizeBytes: Long,
        transferId: TransferId = transferX,
    ) {
        val chunkCount = ((sizeBytes + CHUNK - 1) / CHUNK).toInt().coerceAtLeast(1)
        session.transfer.sink!!.submit(
            TransferMessage.Offer(transferId, sizeBytes, CHUNK.toInt(), chunkCount, BULK_PORT, "ab".repeat(32)),
            session.readGeneration(),
        )
    }

    private fun stateOf(coordinator: SharedLibraryCoordinator) = coordinator.downloadStates.value[hashX.value]

    // ---- transfer admission --------------------------------------------------------------------------

    @Test
    fun `an offer matching its manifest entry with room to spare downloads and verifies`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)

            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, PAYLOAD_BYTES.toLong())
            advanceUntilIdle()

            assertEquals(TransferStatus.COMPLETE, stateOf(coordinator)?.status)
            assertTrue(cacheStorage.hasMediaFile(hashX))
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `an offer larger than the manifest entry is refused before anything is written`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)

            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, 2_000_000_000L) // within the 2 GiB protocol cap, but not what the manifest said
            advanceUntilIdle()

            assertEquals(TransferError.SIZE_MISMATCH, stateOf(coordinator)?.error)
            assertTrue(bulk.fetchCalls.isEmpty(), "no bulk connection was opened")
            assertFalse(cacheStorage.partFile(hashX).exists(), "no .part was created")
            assertTrue(session.transfer.sent.any { it is TransferMessage.Cancel && it.reason == "error" }, "the provider was released")
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `an offer that does not fit with the reserve is refused as disk full`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)
            freeBytes = TransferAdmission.STORAGE_RESERVE_BYTES + PAYLOAD_BYTES - 1

            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, PAYLOAD_BYTES.toLong())
            advanceUntilIdle()

            assertEquals(TransferError.DISK_FULL, stateOf(coordinator)?.error)
            assertTrue(bulk.fetchCalls.isEmpty())
            assertFalse(cacheStorage.partFile(hashX).exists())
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `unreadable free space fails closed`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)
            freeBytes = null

            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, PAYLOAD_BYTES.toLong())
            advanceUntilIdle()

            assertEquals(TransferError.IO_ERROR, stateOf(coordinator)?.error)
            assertTrue(bulk.fetchCalls.isEmpty())
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `more bytes than declared are refused before they reach disk and the part is removed`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            // The provider declares (and the manifest agrees on) 1 000 bytes, then sends 4 096.
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)

            coordinator.requestDownload(entry(sizeBytes = DECLARED_SMALL))
            runCurrent()
            offer(session, DECLARED_SMALL)
            advanceUntilIdle()

            assertEquals(TransferError.PROTOCOL_ERROR, stateOf(coordinator)?.error)
            assertFalse(cacheStorage.partFile(hashX).exists(), "the partial file was deleted")
            assertFalse(cacheStorage.hasMediaFile(hashX), "nothing was promoted")
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `storage that cannot open the part fails the download and does not wedge the queue`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk = FakeBulkTransportPort().apply { fetchPayload = payload }
            val (coordinator, scope) = newCoordinator(session, bulk)
            // A file where the `incoming/` directory must go: opening the `.part` throws.
            val incoming = cacheStorage.partFile(hashX).parentFile
            incoming.parentFile.mkdirs()
            incoming.writeText("not a directory")

            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, PAYLOAD_BYTES.toLong())
            advanceUntilIdle()
            assertEquals(TransferError.IO_ERROR, stateOf(coordinator)?.error)

            // The queue moved on: a second download is negotiated rather than stuck behind the first.
            val otherHash = ContentHash("sha256:" + "e".repeat(64))
            coordinator.requestDownload(entry(hash = otherHash, index = 1))
            advanceUntilIdle()
            assertTrue(session.transfer.sent.any { it is TransferMessage.Request && it.contentHash == otherHash })
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `a revocation mid-transfer closes the bulk transport, fails the download and removes the part`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val bulk =
                FakeBulkTransportPort().apply {
                    fetchGate = CompletableDeferred()
                    fetchOutcome = BulkFetchOutcome.CONNECTION_LOST
                }
            val (coordinator, scope) = newCoordinator(session, bulk)
            coordinator.requestDownload(entry())
            runCurrent()
            offer(session, PAYLOAD_BYTES.toLong())
            runCurrent()
            assertEquals(TransferStatus.TRANSFERRING, stateOf(coordinator)?.status)

            // What ControlSessionManager.revokePeer emits for the forgotten phone's live session.
            session.linkDown = true
            session.emitEvent(ControlEvent.LinkLost(LinkLossReason.BYE, retiredAuthGeneration = 1L))
            advanceUntilIdle()

            assertTrue(bulk.closeCallCount > 0, "the bulk listener and every token died with the session")
            assertEquals(TransferStatus.FAILED, stateOf(coordinator)?.status)
            assertFalse(cacheStorage.partFile(hashX).exists())
            assertTrue(session.transfer.sent.none { it is TransferMessage.Result && it.ok })
            scope.coroutineContext[Job]!!.cancel()
        }

    // ---- manifest staging ----------------------------------------------------------------------------

    private fun submit(
        session: FakeTransferSessionPort,
        message: ManifestMessage,
    ) = session.manifest.sink!!.submit(message, session.readGeneration())

    private fun begin(
        total: Int,
        pages: Int?,
    ) = ManifestMessage.Begin(ManifestId(MANIFEST_ID), ManifestKind.FULL, 1, null, total, 0, pages, "ridelink-manifest-v1")

    private fun page(
        index: Int,
        entries: List<ManifestEntry>,
    ) = ManifestMessage.Page(ManifestId(MANIFEST_ID), 1, index, entries, emptyList())

    private fun end(
        entries: List<ManifestEntry>,
        pages: Int,
    ) = ManifestMessage.End(ManifestId(MANIFEST_ID), 1, pages, entries.size, 0, ManifestPaging.digest(entries, emptyList()))

    private fun library(size: Int): List<ManifestEntry> =
        (0 until size).map { i -> entry(hash = ContentHash("sha256:" + i.toString(16).padStart(64, 'f')), index = i) }

    @Test
    fun `a five-thousand-track library still synchronises`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val entries = library(5_000).map(ManifestPaging::clampEntry)
            val pages = ManifestPaging.paginate(entries)

            submit(session, begin(entries.size, pages.size))
            pages.forEachIndexed { i, p -> submit(session, page(i, p)) }
            submit(session, end(entries, pages.size))
            advanceUntilIdle()

            assertEquals(5_000, coordinator.remoteEntries.value.size)
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `an announcement over the staging limit is refused and the previous catalogue stays`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val one = listOf(entry())
            submit(session, begin(1, 1))
            submit(session, page(0, one))
            submit(session, end(one, 1))
            advanceUntilIdle()
            assertEquals(1, coordinator.remoteEntries.value.size)

            submit(session, begin((ManifestStagingLimits.MAX_ITEMS + 1).toInt(), null))
            submit(session, page(0, one))
            submit(session, end(one, 1))
            advanceUntilIdle()
            assertEquals(one.map { it.contentHash }, coordinator.remoteEntries.value.map { it.contentHash })
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `pages past the announced entry count are refused before the end`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val many = library(300).map(ManifestPaging::clampEntry)
            submit(session, begin(1, 1)) // announces one entry …
            submit(session, page(0, many.take(256))) // … and sends 256
            submit(session, page(1, many.drop(256)))
            submit(session, end(many, 2))
            advanceUntilIdle()
            assertTrue(coordinator.remoteEntries.value.isEmpty())
            scope.coroutineContext[Job]!!.cancel()
        }

    /**
     * PROTOCOL §8.1 rule 6 was modelled by the state machine and fired by nothing: staging opened by a
     * BEGIN that never finished stayed in memory for the whole session, and a late END could still
     * commit it. Now the deadline releases it.
     */
    @Test
    fun `an incomplete synchronisation expires and a late end cannot commit it`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val two = library(2).map(ManifestPaging::clampEntry)
            submit(session, begin(2, 2))
            submit(session, page(0, two.take(1)))
            runCurrent()
            advanceTimeBy(MANIFEST_PAGE_TIMEOUT_MS - 1)
            runCurrent()
            submit(session, page(1, two.drop(1))) // still in time: re-arms the deadline
            runCurrent()
            advanceTimeBy(MANIFEST_PAGE_TIMEOUT_MS + 1)
            runCurrent()

            submit(session, end(two, 2)) // after the deadline
            advanceUntilIdle()
            assertTrue(coordinator.remoteEntries.value.isEmpty(), "an expired synchronisation must never commit")
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `a synchronisation that keeps sending inside the deadline still commits`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val two = library(2).map(ManifestPaging::clampEntry)
            submit(session, begin(2, 2))
            submit(session, page(0, two.take(1)))
            runCurrent()
            advanceTimeBy(MANIFEST_PAGE_TIMEOUT_MS - 1)
            submit(session, page(1, two.drop(1)))
            runCurrent()
            advanceTimeBy(MANIFEST_PAGE_TIMEOUT_MS - 1)
            submit(session, end(two, 2))
            advanceUntilIdle()
            assertEquals(2, coordinator.remoteEntries.value.size)
            scope.coroutineContext[Job]!!.cancel()
        }

    /**
     * Phase 4A P4 (PROTOCOL §8.1 rule 12, ADR-013 Amendment A2): rule 6 is re-armed by every page, so one
     * item every 9 s kept a 50 000-item synchronisation — and its staging — open for ≈139 h. The whole
     * synchronisation now has 300 s from its `MANIFEST_BEGIN`, however steadily it keeps sending.
     */
    @Test
    fun `pages dripped inside the per-frame deadline cannot keep a synchronisation open past the whole-sync deadline`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val dripMs = MANIFEST_PAGE_TIMEOUT_MS - 1_000
            val pages = (MANIFEST_SYNC_TIMEOUT_MS / dripMs + 2).toInt() // runs past the 300 s mark
            val drip = library(pages).map(ManifestPaging::clampEntry)
            submit(session, begin(drip.size, drip.size))
            drip.forEachIndexed { i, one ->
                submit(session, page(i, listOf(one)))
                runCurrent()
                advanceTimeBy(dripMs) // never long enough for rule 6
            }
            submit(session, end(drip, drip.size))
            advanceUntilIdle()
            assertTrue(coordinator.remoteEntries.value.isEmpty(), "a synchronisation outlived its 300 s and committed")
            scope.coroutineContext[Job]!!.cancel()
        }

    @Test
    fun `the same drip inside the whole-sync deadline still commits`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val dripMs = MANIFEST_PAGE_TIMEOUT_MS - 1_000
            val pages = (MANIFEST_SYNC_TIMEOUT_MS / dripMs - 2).toInt() // ends before the 300 s mark
            val drip = library(pages).map(ManifestPaging::clampEntry)
            submit(session, begin(drip.size, drip.size))
            drip.forEachIndexed { i, one ->
                submit(session, page(i, listOf(one)))
                runCurrent()
                advanceTimeBy(dripMs)
            }
            submit(session, end(drip, drip.size))
            advanceUntilIdle()
            assertEquals(pages, coordinator.remoteEntries.value.size)
            scope.coroutineContext[Job]!!.cancel()
        }

    /** Phase 4A P4: a page that stages nothing ends the synchronisation and releases what it had staged. */
    @Test
    fun `an empty page ends the synchronisation and nothing it staged can commit`() =
        runTest {
            val session = FakeTransferSessionPort(generation = 1L, peerSpki = peerA)
            val (coordinator, scope) = newCoordinator(session, FakeBulkTransportPort())
            runCurrent()
            val two = library(2).map(ManifestPaging::clampEntry)
            // The totals still balance at END (2 entries, 2 pages), so only the empty-page rule refuses this:
            // under the previous rule it committed.
            submit(session, begin(2, 2))
            submit(session, page(0, emptyList()))
            submit(session, page(1, two))
            submit(session, end(two, 2))
            advanceUntilIdle()
            assertTrue(coordinator.remoteEntries.value.isEmpty(), "a synchronisation with an empty page committed")
            scope.coroutineContext[Job]!!.cancel()
        }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MANIFEST_ID = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        const val PAYLOAD_BYTES = 4_096
        const val DECLARED_SMALL = 1_000L
        const val CHUNK = 65_536L
        const val BULK_PORT = 45_000
        const val PLENTY = 64L * 1024 * 1024 * 1024
        const val MANIFEST_PAGE_TIMEOUT_MS = 10_000L
        const val MANIFEST_SYNC_TIMEOUT_MS = 300_000L
    }
}
