import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/keepalive/ (STATUS §4 problem 158, ADR-031 §3): keepalive `PONG` correlation, replayed
/// step by step. Android's `PingLedgerVectorTest` replays the same file.
final class PingLedgerVectorTests: XCTestCase {
    private func root() throws -> [String: Any] {
        try Vectors.loadJSON("keepalive/ping_ledger_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
    }

    func testConstantsAreTheOnesTheFilePins() throws {
        let constants = try root().dict("constants")
        XCTAssertEqual(constants.int64("retention_us"), PingLedger.retentionUs)
        XCTAssertEqual(constants.int("capacity"), PingLedger.capacity)
        // Retention is PROTOCOL §1's loss threshold by definition, not by coincidence.
        XCTAssertEqual(constants.int64("keepalive_lost_threshold_us"), PingLedger.retentionUs)
    }

    func testEveryCase() throws {
        let cases = try root().array("cases") as! [[String: Any]] // swiftlint:disable:this force_cast
        XCTAssertGreaterThanOrEqual(cases.count, 13, "every case the generator writes is replayed")
        for testCase in cases {
            let name = testCase.str("name")
            var ledger = PingLedger()
            for (index, step) in (testCase.array("steps") as! [[String: Any]]).enumerated() { // swiftlint:disable:this force_cast
                let at = "[\(name)] step \(index + 1)"
                switch step.str("op") {
                case "issue":
                    XCTAssertEqual(
                        ledger.issue(proposedT1: step.int64("proposed_t1"), nowUs: step.int64("now_us")),
                        step.int64("expect_t1"), "t1 at \(at)")
                case "pong":
                    XCTAssertEqual(
                        ledger.match(t1: step.int64("t1"), nowUs: step.int64("now_us")),
                        step.boolVal("expect_matched"), "matched at \(at)")
                case "clear":
                    ledger.clear()
                default:
                    XCTFail("unknown op at \(at)")
                }
                XCTAssertEqual(ledger.count, step.int("expect_size"), "held after \(at)")
            }
        }
    }
}
