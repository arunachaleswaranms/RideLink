import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/connection-admission/ (ADR-030; SEC-002, SEC-004): the pairing-attempt limit,
/// the unauthenticated-handshake admission bound and the pre-authentication frame budget, replayed
/// step by step; and ADR-030 Amendment A2's pairing permission and window and ADR-012 Amendment A3's
/// security-alert gate. Android's `ConnectionAdmissionVectorTest` replays the same file.
final class ConnectionAdmissionVectorTests: XCTestCase {
    private func root() throws -> [String: Any] {
        try Vectors.loadJSON("connection-admission/connection_admission_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
    }

    private func rows(_ key: String) throws -> [[String: Any]] {
        try root().array(key) as! [[String: Any]] // swiftlint:disable:this force_cast
    }

    func testConstantsAreTheOnesTheFilePins() throws {
        let constants = try root()["constants"] as! [String: Any] // swiftlint:disable:this force_cast
        XCTAssertEqual(constants.int("max_pairing_attempts_per_window"), ConnectionAdmission.maxPairingAttemptsPerWindow)
        XCTAssertEqual(constants.int64("pairing_attempt_window_us"), ConnectionAdmission.pairingAttemptWindowUs)
        XCTAssertEqual(constants.int("max_tracked_pairing_addresses"), ConnectionAdmission.maxTrackedPairingAddresses)
        XCTAssertEqual(constants.int("max_pending_handshakes"), ConnectionAdmission.maxPendingHandshakes)
        XCTAssertEqual(constants.int("max_pending_handshakes_per_address"), ConnectionAdmission.maxPendingHandshakesPerAddress)
        XCTAssertEqual(constants.int64("tls_handshake_deadline_ms"), ConnectionAdmission.tlsHandshakeDeadlineMs)
        XCTAssertEqual(constants.int64("handoff_deadline_ms"), ConnectionAdmission.handoffDeadlineMs)
        XCTAssertEqual(constants.int64("pairing_deadline_ms"), ConnectionAdmission.pairingDeadlineMs)
        XCTAssertEqual(constants.int("max_unproductive_pre_auth_frames"), ConnectionAdmission.maxUnproductivePreAuthFrames)
        XCTAssertEqual(constants.int64("bulk_token_read_deadline_ms"), ConnectionAdmission.bulkTokenReadDeadlineMs)
        XCTAssertEqual(constants.int64("pairing_mode_window_ms"), ConnectionAdmission.pairingModeWindowMs)
    }

    /// ADR-030 Amendment A2.
    func testPairingPermission() throws {
        let all = try rows("pairing_permission")
        XCTAssertEqual(all.count, 4, "the table is the complete cross-product")
        for row in all {
            let stored = row.boolVal("trusted_peer_stored")
            let open = row.boolVal("pairing_mode_open")
            XCTAssertEqual(
                PairingPermission.permitsPairing(trustedPeerStored: stored, pairingModeOpen: open),
                row.boolVal("permits_pairing"), "stored=\(stored) open=\(open)")
        }
    }

    func testPairingModeWindow() throws {
        let all = try rows("pairing_mode_window")
        XCTAssertFalse(all.isEmpty)
        for row in all {
            let name = row.str("name")
            var window = PairingModeWindow(windowUs: row.int64("window_us"))
            for (index, step) in (row.array("steps") as! [[String: Any]]).enumerated() { // swiftlint:disable:this force_cast
                switch step.str("op") {
                case "open": window.open(nowUs: step.int64("now_us"))
                case "close": window.close()
                case "is_open":
                    XCTAssertEqual(window.isOpen(nowUs: step.int64("now_us")), step.boolVal("open"), "[\(name)] step \(index + 1)")
                default: XCTFail("[\(name)] unknown op")
                }
            }
        }
    }

    /// ADR-012 Amendment A3.
    func testSecurityAlerts() throws {
        let all = try rows("security_alerts")
        XCTAssertFalse(all.isEmpty)
        for row in all {
            let name = row.str("name")
            var gate = SecurityAlertGate()
            for (index, step) in (row.array("steps") as! [[String: Any]]).enumerated() { // swiftlint:disable:this force_cast
                let code = step["code"] as? String
                var shown: Bool?
                switch step.str("op") {
                case "solicited": shown = gate.solicited(code ?? "")
                case "unsolicited": shown = gate.unsolicited(code ?? "")
                case "dismiss": gate.dismiss()
                case "new_discovery_session": gate.newDiscoverySession()
                default: XCTFail("[\(name)] unknown op")
                }
                if let expected = step["shown"] as? Bool {
                    XCTAssertEqual(shown, expected, "[\(name)] shown at step \(index + 1)")
                }
                XCTAssertEqual(gate.current, step["current_after"] as? String, "[\(name)] on screen after step \(index + 1)")
                XCTAssertEqual(gate.suppressedUnsolicited, step.int("suppressed_after"), "[\(name)] suppressed after step \(index + 1)")
            }
        }
    }

    func testPairingAttempts() throws {
        let all = try rows("pairing_attempts")
        XCTAssertFalse(all.isEmpty)
        for row in all {
            let name = row.str("name")
            var limiter = PairingAttemptLimiter(
                maxAttempts: row.int("max_attempts"),
                windowUs: row.int64("window_us"),
                maxTrackedAddresses: row.int("max_tracked"))
            for (index, step) in (row.array("steps") as! [[String: Any]]).enumerated() { // swiftlint:disable:this force_cast
                let admitted = limiter.tryBegin(address: step.str("address"), nowUs: step.int64("now_us"))
                XCTAssertEqual(admitted, step.boolVal("admitted"), "[\(name)] step \(index + 1)")
                XCTAssertEqual(limiter.trackedAddressCount, step.int("tracked_after"), "[\(name)] tracked after step \(index + 1)")
            }
        }
    }

    func testHandshakeAdmission() throws {
        let all = try rows("handshake_admission")
        XCTAssertFalse(all.isEmpty)
        for row in all {
            let name = row.str("name")
            var admission = HandshakeAdmission(maxPending: row.int("max_pending"), maxPerAddress: row.int("max_per_address"))
            for (index, step) in (row.array("steps") as! [[String: Any]]).enumerated() { // swiftlint:disable:this force_cast
                let address = step.str("address")
                switch step.str("op") {
                case "admit":
                    XCTAssertEqual(admission.tryAdmit(address), step.boolVal("admitted"), "[\(name)] step \(index + 1)")
                case "release":
                    admission.release(address)
                default:
                    XCTFail("[\(name)] unknown op")
                }
                XCTAssertEqual(admission.pending, step.int("pending_after"), "[\(name)] pending after step \(index + 1)")
                XCTAssertEqual(admission.pendingFor(address), step.int("pending_for_address_after"), "[\(name)] step \(index + 1)")
            }
        }
    }

    func testPreAuthenticationBudget() throws {
        let all = try rows("pre_auth_budget")
        XCTAssertFalse(all.isEmpty)
        for row in all {
            var budget = PreAuthenticationFrameBudget(limit: row.int("limit"))
            for (index, expected) in (row.array("close_after_each") as! [Bool]).enumerated() { // swiftlint:disable:this force_cast
                XCTAssertEqual(budget.spend(), expected, "[\(row.str("name"))] frame \(index + 1)")
            }
        }
    }
}
