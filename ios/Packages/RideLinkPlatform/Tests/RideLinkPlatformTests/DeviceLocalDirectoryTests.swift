import CryptoKit
import Foundation
import RideLinkCore
import XCTest
@testable import RideLinkPlatform

/// SEC-006 / ARCHITECTURE §11 item 8: the three `Application Support/RideLink/` directories are
/// excluded from backup, and being excluded changes nothing about how the app uses them.
///
/// Runs on macOS under `swift test`, where `isExcludedFromBackup` is the same `URLResourceValues`
/// key backed by the same extended attribute. Whether an iPhone's iCloud backup and device-to-device
/// transfer then leave the directories behind is a device check (TEST_PLAN, "Security remediation
/// additions"), not this one.
final class DeviceLocalDirectoryTests: XCTestCase {
    private var root: URL!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("DeviceLocalDirectoryTests-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    private func isExcluded(_ url: URL) throws -> Bool {
        // A fresh URL: URL caches resource values, and the question is what is on disk now.
        try URL(fileURLWithPath: url.path).resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true
    }

    func testEachRideLinkDirectoryIsCreatedAndExcluded() throws {
        for name in ["security", "music", "transfer_cache"] {
            let directory = root.appendingPathComponent("RideLink/\(name)", isDirectory: true)
            XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))

            XCTAssertEqual(directory, try DeviceLocalDirectory.prepare(directory))

            var isDirectory: ObjCBool = false
            XCTAssertTrue(FileManager.default.fileExists(atPath: directory.path, isDirectory: &isDirectory))
            XCTAssertTrue(isDirectory.boolValue)
            XCTAssertTrue(try isExcluded(directory), name)
        }
    }

    /// "Restored when required": a directory whose flag was lost — or one some other code created
    /// first — is excluded again by the next launch's `prepare`, and its contents survive that.
    func testALostFlagIsRestoredAndContentsAreKept() throws {
        let directory = root.appendingPathComponent("RideLink/music", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let file = directory.appendingPathComponent("library.sqlite")
        try Data("kept".utf8).write(to: file)
        XCTAssertFalse(try isExcluded(directory))

        try DeviceLocalDirectory.prepare(directory)
        XCTAssertTrue(try isExcluded(directory))

        var cleared = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = false
        try cleared.setResourceValues(values)
        XCTAssertFalse(try isExcluded(directory))

        try DeviceLocalDirectory.prepare(directory)
        try DeviceLocalDirectory.prepare(directory) // idempotent
        XCTAssertTrue(try isExcluded(directory))
        XCTAssertEqual("kept", String(decoding: try Data(contentsOf: file), as: UTF8.self))
    }

    /// The trusted-peer store writes `.atomic` (temp file plus rename), which would drop a flag set on
    /// the file itself — the reason the exclusion is on the directory. Pins written into an excluded
    /// directory read back unchanged in a fresh store, which is what a trusted reconnect relies on.
    func testTrustedPeersPersistAndReloadInsideTheExcludedDirectory() throws {
        let directory = try DeviceLocalDirectory.prepare(root.appendingPathComponent("RideLink/security", isDirectory: true))
        let url = directory.appendingPathComponent("trusted_peers.json")
        let peer = TrustedPeer(
            peerId: PeerId("bbbbbbbbbbbbbbbb"),
            identitySpkiSha256: SpkiHash("sha256:" + String(repeating: "ab", count: 32)),
            displayName: "Pillion",
            pairedAtEpochSeconds: 1_790_000_000,
            lastSeenAtEpochSeconds: 1_790_000_000
        )
        try FileTrustedPeerStore(url: url).remember(peer)

        try DeviceLocalDirectory.prepare(directory) // the next launch
        XCTAssertTrue(try isExcluded(directory))
        XCTAssertEqual(peer, FileTrustedPeerStore(url: url).byPeerId(PeerId("bbbbbbbbbbbbbbbb")))
    }
}

/// An attribute whose behaviour each test scripts, so the failure the real container never produces
/// on demand can be driven: `exclude` throwing, a set that does not read back, and recovery.
private final class ScriptedAttribute: BackupExclusionAttribute, @unchecked Sendable {
    struct Failure: Error {}
    private let lock = NSLock()
    private var excluded = false
    private var _excludeCalls = 0
    /// While true, `exclude` throws.
    var excludeThrows = false
    /// While true, `exclude` "succeeds" but nothing changes.
    var excludeIsIgnored = false

    var excludeCalls: Int { lock.withLock { _excludeCalls } }
    func clearFlag() { lock.withLock { excluded = false } }

    func isExcluded(_ url: URL) throws -> Bool { lock.withLock { excluded } }

    func exclude(_ url: URL) throws {
        try lock.withLock {
            _excludeCalls += 1
            if excludeThrows { throw Failure() }
            if !excludeIsIgnored { excluded = true }
        }
    }
}

/// Records what a write guard reported.
private final class FailureLog: @unchecked Sendable {
    private let lock = NSLock()
    private var _count = 0
    var count: Int { lock.withLock { _count } }
    func record(_: any Error) { lock.withLock { _count += 1 } }
}

/// SEC-006's mandatory half: a failure to apply the exclusion is reported and refuses the write
/// that would have added data, every write retries, and nothing changes when it succeeds.
final class BackupExclusionEnforcementTests: XCTestCase {
    private var root: URL!
    private let attribute = ScriptedAttribute()
    private let failures = FailureLog()

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("BackupExclusionEnforcementTests-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    private func guardFor(_ directory: URL) -> @Sendable () throws -> Void {
        DeviceLocalDirectory.writeGuard(for: directory, attribute: attribute) { [failures] in failures.record($0) }
    }

    private func peer(_ id: String, _ spkiByte: String = "ab") -> TrustedPeer {
        TrustedPeer(
            peerId: PeerId(id),
            identitySpkiSha256: SpkiHash("sha256:" + String(repeating: spkiByte, count: 32)),
            displayName: "Pillion",
            pairedAtEpochSeconds: 1_790_000_000,
            lastSeenAtEpochSeconds: 1_790_000_000
        )
    }

    // MARK: - prepare and the guard

    func testPrepareThrowsWhenTheAttributeCannotBeSetOrDoesNotReadBack() throws {
        attribute.excludeThrows = true
        XCTAssertThrowsError(try DeviceLocalDirectory.prepare(root, attribute: attribute))

        attribute.excludeThrows = false
        attribute.excludeIsIgnored = true
        XCTAssertThrowsError(try DeviceLocalDirectory.prepare(root, attribute: attribute)) {
            XCTAssertEqual($0 as? BackupExclusionNotApplied, BackupExclusionNotApplied())
        }
    }

    func testPrepareDoesNotRewriteAnAttributeThatIsAlreadySet() throws {
        try DeviceLocalDirectory.prepare(root, attribute: attribute)
        try DeviceLocalDirectory.prepare(root, attribute: attribute)
        XCTAssertEqual(attribute.excludeCalls, 1)
    }

    func testTheGuardReportsEveryFailureAndRetriesOnEveryCall() throws {
        let writeGuard = guardFor(root)
        attribute.excludeThrows = true
        XCTAssertThrowsError(try writeGuard())
        XCTAssertThrowsError(try writeGuard())
        XCTAssertEqual(failures.count, 2, "each refusal is reported, none is swallowed")

        attribute.excludeThrows = false
        XCTAssertNoThrow(try writeGuard())
        XCTAssertEqual(failures.count, 2)

        attribute.clearFlag() // a lost flag
        XCTAssertNoThrow(try writeGuard())
        XCTAssertTrue(try attribute.isExcluded(root), "restored by the next write")
    }

    // MARK: - security/: trusted_peers.json

    func testAPinIsHeldInMemoryAndNotWrittenWhileTheExclusionFails() throws {
        let url = root.appendingPathComponent("trusted_peers.json")
        attribute.excludeThrows = true
        let store = FileTrustedPeerStore(url: url, beforeWrite: guardFor(root))

        XCTAssertNoThrow(try store.remember(peer("bbbbbbbbbbbbbbbb")), "pairing is not failed (it would read as pin_mismatch)")
        XCTAssertEqual(store.byPeerId(PeerId("bbbbbbbbbbbbbbbb"))?.displayName, "Pillion", "trusted for this process")
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path), "nothing written")
        XCTAssertEqual(failures.count, 1)

        // Retry: the next write after the exclusion applies persists what was held in memory.
        attribute.excludeThrows = false
        try store.remember(peer("cccccccccccccccc", "cd"))
        let reloaded = FileTrustedPeerStore(url: url)
        XCTAssertNotNil(reloaded.byPeerId(PeerId("bbbbbbbbbbbbbbbb")))
        XCTAssertNotNil(reloaded.byPeerId(PeerId("cccccccccccccccc")))
    }

    func testAForgetStaysDurableAndAddsNothingWhileTheExclusionFails() throws {
        let url = root.appendingPathComponent("trusted_peers.json")
        let store = FileTrustedPeerStore(url: url, beforeWrite: guardFor(root))
        try store.remember(peer("aaaaaaaaaaaaaaaa"))
        try store.remember(peer("dddddddddddddddd", "dd"))

        attribute.clearFlag()
        attribute.excludeThrows = true
        try store.remember(peer("bbbbbbbbbbbbbbbb", "cd")) // memory only
        store.forget(PeerId("aaaaaaaaaaaaaaaa"))

        let reloaded = FileTrustedPeerStore(url: url)
        XCTAssertNil(reloaded.byPeerId(PeerId("aaaaaaaaaaaaaaaa")), "a forgotten pin must not return at the next launch")
        XCTAssertNil(reloaded.byPeerId(PeerId("bbbbbbbbbbbbbbbb")), "a pin held in memory is not written by the forget")
        XCTAssertNotNil(reloaded.byPeerId(PeerId("dddddddddddddddd")), "what the file already held survives")
        XCTAssertNil(store.byPeerId(PeerId("aaaaaaaaaaaaaaaa")))
        XCTAssertNotNil(store.byPeerId(PeerId("bbbbbbbbbbbbbbbb")))
    }

    func testTrustStoreBehaviourIsUnchangedWhenTheExclusionApplies() throws {
        let url = root.appendingPathComponent("trusted_peers.json")
        let store = FileTrustedPeerStore(url: url, beforeWrite: guardFor(root))
        try store.remember(peer("bbbbbbbbbbbbbbbb"))
        XCTAssertThrowsError(try store.remember(peer("bbbbbbbbbbbbbbbb", "ef")), "ADR-012's pin-replacement refusal is untouched")
        XCTAssertNotNil(FileTrustedPeerStore(url: url).byPeerId(PeerId("bbbbbbbbbbbbbbbb")))
        XCTAssertEqual(failures.count, 0)
    }

    // MARK: - security/: peer_id

    func testPeerIdIsNotWrittenWhileTheExclusionFailsAndIsWrittenOnRetry() throws {
        let url = root.appendingPathComponent("peer_id")
        attribute.excludeThrows = true
        let unsaved = LocalPeerIdStore(url: url, beforeWrite: guardFor(root)).loadOrCreate()
        XCTAssertNotNil(PeerId.parse(unsaved.value))
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))

        attribute.excludeThrows = false
        let saved = LocalPeerIdStore(url: url, beforeWrite: guardFor(root)).loadOrCreate()
        XCTAssertEqual(LocalPeerIdStore(url: url, beforeWrite: guardFor(root)).loadOrCreate(), saved, "stable once written")
    }

    // MARK: - transfer_cache/

    func testNoTransferBytesReachDiskWhileTheExclusionFailsAndTheNextTransferRetries() throws {
        let storage = CacheStorage(root: root, beforeWrite: guardFor(root))
        let bytes = Data((0..<10_000).map { UInt8($0 % 251) })
        let hash = ContentHash("sha256:" + SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined())

        attribute.excludeThrows = true
        XCTAssertThrowsError(try storage.openPartForWrite(hash))
        XCTAssertFalse(FileManager.default.fileExists(atPath: storage.partFile(hash).path))

        attribute.excludeThrows = false
        let handle = try storage.openPartForWrite(hash)
        try storage.appendChunk(handle, bytes: bytes)
        try handle.close()

        // The flag is lost between the download and the commit, and cannot be re-applied.
        attribute.clearFlag()
        attribute.excludeThrows = true
        XCTAssertEqual(storage.promote(hash, expectedSizeBytes: Int64(bytes.count)), .ioError)
        XCTAssertFalse(storage.hasMediaFile(hash))
        XCTAssertFalse(FileManager.default.fileExists(atPath: storage.partFile(hash).path), "the partial is removed")

        attribute.excludeThrows = false
        let retry = try storage.openPartForWrite(hash)
        try storage.appendChunk(retry, bytes: bytes)
        try retry.close()
        XCTAssertEqual(storage.promote(hash, expectedSizeBytes: Int64(bytes.count)), .promoted)
        XCTAssertEqual(failures.count, 2)
    }

    /// The real attribute through the guard: what the app wires.
    func testTheRealAttributeThroughTheGuardExcludesTheDirectory() throws {
        try DeviceLocalDirectory.writeGuard(for: root) { [failures] in failures.record($0) }()
        XCTAssertTrue(try FileSystemBackupExclusion().isExcluded(root))
        XCTAssertEqual(failures.count, 0)
    }
}
