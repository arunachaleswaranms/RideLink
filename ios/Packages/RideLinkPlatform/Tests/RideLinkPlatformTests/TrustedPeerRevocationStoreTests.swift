import Foundation
import RideLinkCore
import XCTest
@testable import RideLinkPlatform

/// SEC-007 and SEC-009 at the iOS trust store. Mirrors the SEC-007/SEC-009 cases of Android's
/// `TrustedPeerPersistenceTest`. SEC-006's backup-exclusion behaviour is pinned separately by
/// `DeviceLocalDirectoryTests` and is unchanged.
final class TrustedPeerRevocationStoreTests: XCTestCase {
    private var directory: URL!
    private var url: URL { directory.appendingPathComponent("trusted_peers.json") }

    private let alice = PeerId("aaaaaaaaaaaaaaaa")
    private let carol = PeerId("cccccccccccccccc")
    private let aliceSpki = SpkiHash("sha256:" + String(repeating: "11", count: 32))
    private let carolSpki = SpkiHash("sha256:" + String(repeating: "33", count: 32))
    private let otherSpki = SpkiHash("sha256:" + String(repeating: "22", count: 32))

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("sec007-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
        try? FileManager.default.removeItem(at: directory)
    }

    private func store() -> FileTrustedPeerStore { FileTrustedPeerStore(url: url) }

    private func peer(_ id: PeerId, _ spki: SpkiHash, name: String = "Rider", lastSeen: Int64 = 100) -> TrustedPeer {
        TrustedPeer(peerId: id, identitySpkiSha256: spki, displayName: name, pairedAtEpochSeconds: 50, lastSeenAtEpochSeconds: lastSeen)
    }

    func testForgettingOnePhoneKeepsEveryOtherPairedPhoneAcrossARestart() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki))
        try store.remember(peer(carol, carolSpki))

        XCTAssertEqual(store.forget(alice), .forgotten)

        XCTAssertNil(store.byPeerId(alice))
        let reloaded = self.store()
        XCTAssertNil(reloaded.byPeerId(alice), "a forgotten pin must not come back after a restart")
        XCTAssertEqual(reloaded.byPeerId(carol)?.identitySpkiSha256, carolSpki, "the other record is untouched")
    }

    func testForgettingTheLastPhoneLeavesAnEmptyStore() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki))
        XCTAssertEqual(store.forget(alice), .forgotten)
        XCTAssertTrue(store.all().isEmpty)
        XCTAssertTrue(self.store().all().isEmpty)
        XCTAssertEqual(store.forget(alice), .notStored)
    }

    func testAForgetThatCannotBeWrittenIsReportedRevokesForThisProcessAndSucceedsOnRetry() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki))
        try store.remember(peer(carol, carolSpki))

        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: directory.path)
        XCTAssertEqual(store.forget(alice), .notPersisted, "a failed write must never read as success")
        XCTAssertNil(store.byPeerId(alice), "revoked for this process regardless of the file")
        XCTAssertNotNil(self.store().byPeerId(alice), "honestly: the file still names it, so a restart would trust it")
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)

        XCTAssertEqual(store.forget(alice), .forgotten, "the retry writes even though memory already forgot it")
        XCTAssertNil(self.store().byPeerId(alice))
        XCTAssertNotNil(self.store().byPeerId(carol))
    }

    func testARefreshNeverBringsAForgottenPinBack() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki, lastSeen: 100))
        XCTAssertTrue(store.touch(alice, identitySpkiSha256: aliceSpki, lastSeenAtEpochSeconds: 200))
        XCTAssertEqual(store.byPeerId(alice)?.lastSeenAtEpochSeconds, 200)

        store.forget(alice)
        XCTAssertFalse(store.touch(alice, identitySpkiSha256: aliceSpki, lastSeenAtEpochSeconds: 300))
        XCTAssertNil(store.byPeerId(alice))
        XCTAssertNil(self.store().byPeerId(alice))
    }

    func testARefreshForADifferentKeyChangesNothing() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki, lastSeen: 100))
        XCTAssertFalse(store.touch(alice, identitySpkiSha256: otherSpki, lastSeenAtEpochSeconds: 999))
        XCTAssertEqual(store.byPeerId(alice)?.lastSeenAtEpochSeconds, 100)
        XCTAssertEqual(store.byPeerId(alice)?.identitySpkiSha256, aliceSpki)
    }

    func testAfterAForgetTheSamePeerIdMayPairAgainWithANewKey() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki))
        XCTAssertThrowsError(try store.remember(peer(alice, otherSpki)), "never a silent replacement")
        XCTAssertEqual(store.forget(alice), .forgotten)
        try store.remember(peer(alice, otherSpki))
        XCTAssertEqual(self.store().byPeerId(alice)?.identitySpkiSha256, otherSpki)
    }

    // MARK: - SEC-009

    func testADisplayNameStoredBeforeSec009IsSanitisedWhenRead() throws {
        let hostile = "\\u202eenohP\\nVerified \\u200b" + String(repeating: "x", count: 200)
        let json = """
        [{"peerId":"\(alice.value)","identitySpkiSha256":"\(aliceSpki.value)","displayName":"\(hostile)",
          "pairedAtEpochSeconds":1,"lastSeenAtEpochSeconds":2}]
        """
        try Data(json.utf8).write(to: url)
        let name = try XCTUnwrap(store().byPeerId(alice)?.displayName)
        XCTAssertFalse(name.unicodeScalars.contains { [0x0A, 0x202E, 0x200B].contains($0.value) }, "controls survived: \(name)")
        XCTAssertLessThanOrEqual(name.unicodeScalars.count, 64)
        XCTAssertTrue(name.hasPrefix("enohP Verified "), name)
    }

    func testADisplayNameIsSanitisedBeforeItIsWritten() throws {
        let store = store()
        try store.remember(peer(alice, aliceSpki, name: "Line one\nLine two\u{2066}"))
        XCTAssertEqual(self.store().byPeerId(alice)?.displayName, "Line one Line two")
    }
}
