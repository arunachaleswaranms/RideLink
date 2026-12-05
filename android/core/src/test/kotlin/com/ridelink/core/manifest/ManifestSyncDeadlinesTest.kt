package com.ridelink.core.manifest

import com.ridelink.core.model.ContentHash
import com.ridelink.core.model.ManifestId
import com.ridelink.core.model.QuickId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Phase 4A P4 (SEC-012, PROTOCOL §8.1 rules 6, 11 and 12, ADR-013 Amendment A2): the deadline table, and a
 * refused page releasing its staging. The empty-page rule itself is pinned by the shared
 * `vectors/manifest-paging-errors/`. Mirrors iOS's `ManifestSyncResourceTests`.
 */
class ManifestSyncDeadlinesTest {
    private val manifestId = ManifestId("01ARZ3NDEKTSV4RRFFQ69G5FAV")

    private fun entry(i: Int) =
        ManifestEntry(
            contentHash = ContentHash("sha256:" + i.toString(16).padStart(64, 'a')),
            quickId = QuickId("sha256:" + i.toString(16).padStart(64, 'b')),
            workKey = "artist|title $i|200",
            title = "Title $i",
            artist = "Artist",
            album = "Album",
            durationMs = 200_000,
            codec = "mp3",
            bitrateKbps = 320,
            sizeBytes = 4_000_000,
            filename = "track-$i.mp3",
            hasArtwork = false,
        )

    private fun begin(total: Int = 1) = ManifestSyncEvent.Begin(manifestId, ManifestKind.FULL, 1, null, total, 0)

    private fun page(index: Int) = ManifestSyncEvent.Page(manifestId, 1, index, listOf(entry(index)), emptyList())

    @Test
    fun `only an opening begin arms the whole-sync deadline`() {
        assertEquals(
            ManifestSyncDeadlineEffect.OPENED,
            ManifestSyncDeadlines.effect(begin(), ManifestSyncStepResult.Continue, syncOpen = true),
        )
        assertEquals(
            ManifestSyncDeadlineEffect.CANCEL,
            ManifestSyncDeadlines.effect(begin(), ManifestSyncStepResult.Aborted(ManifestSyncError.RESOURCE_LIMIT), syncOpen = false),
        )
    }

    @Test
    fun `a staged page re-arms only the per-frame deadline`() {
        assertEquals(
            ManifestSyncDeadlineEffect.ADVANCED,
            ManifestSyncDeadlines.effect(page(0), ManifestSyncStepResult.Continue, syncOpen = true),
        )
        assertEquals(
            ManifestSyncDeadlineEffect.CANCEL,
            ManifestSyncDeadlines.effect(page(0), ManifestSyncStepResult.Aborted(ManifestSyncError.SEQUENCE_ERROR), syncOpen = false),
        )
    }

    @Test
    fun `a frame that advances nothing moves no deadline`() {
        val otherAbort = ManifestSyncEvent.Abort(ManifestId("01ARZ3NDEKTSV4RRFFQ69G5FB0"), "cancelled")
        assertEquals(
            ManifestSyncDeadlineEffect.UNCHANGED,
            ManifestSyncDeadlines.effect(otherAbort, ManifestSyncStepResult.Continue, syncOpen = true),
        )
    }

    @Test
    fun `every way a synchronisation ends cancels both deadlines`() {
        val ends =
            listOf(
                ManifestSyncEvent.End(manifestId, 1, 1, 1, 0, "sha256:x") to ManifestSyncStepResult.Committed(1, emptyList(), emptyList()),
                ManifestSyncEvent.Abort(manifestId, "cancelled") to ManifestSyncStepResult.Continue,
                ManifestSyncEvent.Timeout to ManifestSyncStepResult.Aborted(ManifestSyncError.INCOMPLETE),
                ManifestSyncEvent.ControlLinkLost to ManifestSyncStepResult.Continue,
            )
        for ((event, result) in ends) {
            assertEquals(ManifestSyncDeadlineEffect.CANCEL, ManifestSyncDeadlines.effect(event, result, syncOpen = false), "$event")
        }
    }

    @Test
    fun `the deadlines are rule six and rule twelve`() {
        assertEquals(10_000L, ManifestSyncDeadlines.PAGE_TIMEOUT_MS)
        assertEquals(300_000L, ManifestSyncDeadlines.SYNC_TIMEOUT_MS)
    }

    @Test
    fun `an empty page is refused and the refusal releases the staging`() {
        val machine = ManifestSyncStateMachine(0)
        machine.apply(begin(total = 3))
        assertEquals(ManifestSyncStepResult.Continue, machine.apply(page(0)))
        assertTrue(machine.isSyncOpen)
        val refused = machine.apply(ManifestSyncEvent.Page(manifestId, 1, 1, emptyList(), emptyList()))
        assertIs<ManifestSyncStepResult.Aborted>(refused)
        assertEquals(ManifestSyncError.SEQUENCE_ERROR, refused.reason)
        assertFalse(machine.isSyncOpen)
    }
}
