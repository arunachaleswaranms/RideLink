import Foundation
import XCTest
@testable import RideLinkCore

/// Phase 4A P4 (SEC-012, PROTOCOL §8.1 rules 6, 11 and 12, ADR-013 Amendment A2). The empty-page rule is
/// pinned by the shared `vectors/manifest-paging-errors/`; this file pins what the vectors cannot: that
/// staging grows in place when the state lives in a stored property — the coordinator's shape — and the
/// deadline table. Mirrors Android's `ManifestSyncDeadlinesTest`.
final class ManifestSyncResourceTests: XCTestCase {
    private let manifestId = ManifestId("01ARZ3NDEKTSV4RRFFQ69G5FAV")

    private static func hex64(_ i: Int, _ pad: Character) -> String {
        let h = String(i, radix: 16)
        return String(repeating: pad, count: 64 - h.count) + h
    }

    private func entry(_ i: Int) -> ManifestEntry {
        ManifestEntry(
            contentHash: ContentHash("sha256:" + Self.hex64(i, "a")), quickId: QuickId("sha256:" + Self.hex64(i, "b")),
            workKey: "artist|title \(i)|200", title: "Title \(i)", artist: "Artist", album: "Album", durationMs: 200_000,
            codec: "mp3", bitrateKbps: 320, sizeBytes: 4_000_000, filename: "track-\(i).mp3", hasArtwork: false)
    }

    /// The coordinator's shape: the state is a stored property of a reference type and every event is
    /// applied to it in place.
    private final class Holder {
        var state = ManifestSyncState(liveRevision: 0)
    }

    /// 50 000 one-item pages — the drip a hostile peer would use — then `MANIFEST_END`. Staged by copying
    /// the whole array on every page this is ~1.25 × 10⁹ entry copies (the pre-fix iOS shape: minutes of
    /// CPU); in place it is linear. The bound is two orders of magnitude above the linear cost measured
    /// on this machine (≈0.3 s), so it fails only if staging goes quadratic again.
    func testStagingInAStoredStateGrowsInPlaceSoAOneItemPageDripStaysLinear() {
        let total = ManifestStagingLimits.defaultMaxItems
        let entries = (0 ..< Int(total)).map(entry)
        let holder = Holder()
        let started = DispatchTime.now().uptimeNanoseconds
        XCTAssertEqual(
            ManifestSync.apply(.begin(manifestId: manifestId, kind: .full, manifestRevision: 1, baseRevision: nil, totalEntries: entries.count, totalRemoved: 0), to: &holder.state),
            .continue)
        for (index, one) in entries.enumerated() {
            let result = ManifestSync.apply(.page(manifestId: manifestId, manifestRevision: 1, pageIndex: index, entries: [one], removed: []), to: &holder.state)
            guard result == .continue else { return XCTFail("page \(index) refused: \(result)") }
        }
        let end = ManifestSync.apply(
            .end(manifestId: manifestId, manifestRevision: 1, pageCount: entries.count, totalEntries: entries.count, totalRemoved: 0,
                 digest: ManifestPaging.digest(entries: entries, removed: [])),
            to: &holder.state)
        let elapsedMs = (DispatchTime.now().uptimeNanoseconds - started) / 1_000_000
        guard case .committed(1, let committed, _) = end else { return XCTFail("did not commit: \(end)") }
        XCTAssertEqual(committed.count, entries.count)
        XCTAssertFalse(holder.state.isSyncOpen, "the staging was released at the commit")
        print("P4-IOS in-place staging: \(entries.count) one-item pages + END in \(elapsedMs) ms")
        XCTAssertLessThan(elapsedMs, 30_000, "one-item pages cost \(elapsedMs) ms: staging is copying the staged catalogue again")
    }

    func testEveryWayARefusedPageEndsReleasesTheStaging() {
        let holder = Holder()
        _ = ManifestSync.apply(.begin(manifestId: manifestId, kind: .full, manifestRevision: 1, baseRevision: nil, totalEntries: 3, totalRemoved: 0), to: &holder.state)
        XCTAssertEqual(ManifestSync.apply(.page(manifestId: manifestId, manifestRevision: 1, pageIndex: 0, entries: [entry(0)], removed: []), to: &holder.state), .continue)
        XCTAssertTrue(holder.state.isSyncOpen)
        XCTAssertEqual(
            ManifestSync.apply(.page(manifestId: manifestId, manifestRevision: 1, pageIndex: 1, entries: [], removed: []), to: &holder.state),
            .aborted(reason: .sequenceError), "an empty page is refused")
        XCTAssertFalse(holder.state.isSyncOpen, "and the refusal released the staging")
    }

    // MARK: - the deadline table

    private func page(_ index: Int) -> ManifestSyncEvent {
        .page(manifestId: manifestId, manifestRevision: 1, pageIndex: index, entries: [entry(index)], removed: [])
    }

    func testOnlyAnOpeningBeginArmsTheWholeSyncDeadline() {
        let begin = ManifestSyncEvent.begin(manifestId: manifestId, kind: .full, manifestRevision: 1, baseRevision: nil, totalEntries: 1, totalRemoved: 0)
        XCTAssertEqual(ManifestSyncDeadlines.effect(of: begin, result: .continue, syncOpen: true), .opened)
        XCTAssertEqual(ManifestSyncDeadlines.effect(of: begin, result: .aborted(reason: .resourceLimit), syncOpen: false), .cancel)
    }

    func testAStagedPageReArmsOnlyThePerFrameDeadline() {
        XCTAssertEqual(ManifestSyncDeadlines.effect(of: page(0), result: .continue, syncOpen: true), .advanced)
        XCTAssertEqual(ManifestSyncDeadlines.effect(of: page(0), result: .aborted(reason: .sequenceError), syncOpen: false), .cancel)
    }

    /// The iOS coordinator used to re-arm rule 6 after *any* frame while a synchronisation was open, so an
    /// abort naming some other manifest every 9 s kept it open forever.
    func testAFrameThatAdvancesNothingMovesNoDeadline() {
        let otherAbort = ManifestSyncEvent.abort(manifestId: ManifestId("01ARZ3NDEKTSV4RRFFQ69G5FB0"), reason: "cancelled")
        XCTAssertEqual(ManifestSyncDeadlines.effect(of: otherAbort, result: .continue, syncOpen: true), .unchanged)
    }

    func testEveryWayASynchronisationEndsCancelsBothDeadlines() {
        let ends: [(ManifestSyncEvent, ManifestSyncStepResult)] = [
            (.end(manifestId: manifestId, manifestRevision: 1, pageCount: 1, totalEntries: 1, totalRemoved: 0, digest: "sha256:x"),
             .committed(revision: 1, entries: [], removed: [])),
            (.abort(manifestId: manifestId, reason: "cancelled"), .continue),
            (.timeout, .aborted(reason: .incomplete)),
            (.controlLinkLost, .continue),
        ]
        for (event, result) in ends {
            XCTAssertEqual(ManifestSyncDeadlines.effect(of: event, result: result, syncOpen: false), .cancel, "\(event)")
        }
    }

    func testTheDeadlinesAreRuleSixAndRuleTwelve() {
        XCTAssertEqual(ManifestSyncDeadlines.pageTimeoutMs, 10_000)
        XCTAssertEqual(ManifestSyncDeadlines.syncTimeoutMs, 300_000)
    }
}
