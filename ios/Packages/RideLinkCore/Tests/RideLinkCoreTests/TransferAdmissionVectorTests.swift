import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/transfer-admission/ (SEC-012, ADR-023 Amendment A8): whether an offered file may
/// be written at all, and the bytes it may then write. Android's `TransferAdmissionVectorTest` replays
/// the same file.
final class TransferAdmissionVectorTests: XCTestCase {
    private func root() throws -> [String: Any] {
        try Vectors.loadJSON("transfer-admission/transfer_admission_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
    }

    func testConstantsAreTheOnesTheFilePins() throws {
        let constants = try root().dict("constants")
        XCTAssertEqual(constants.int64("max_transfer_bytes"), TransferBounds.maxTransferSizeBytes)
        XCTAssertEqual(constants.int64("storage_reserve_bytes"), TransferAdmission.storageReserveBytes)
    }

    func testAdmission() throws {
        let rows = try root().array("admission")
        XCTAssertGreaterThan(rows.count, 0)
        for element in rows {
            let row = element as! [String: Any] // swiftlint:disable:this force_cast
            let decision = TransferAdmission.decide(
                offeredSizeBytes: row.int64("offered_size_bytes"),
                manifestSizeBytes: row.int64Opt("manifest_size_bytes"),
                availableBytes: row.int64Opt("available_bytes")
            )
            XCTAssertEqual(decision.rawValue, row.str("expect"), row.str("name"))
        }
    }

    func testByteBudget() throws {
        let rows = try root().array("byte_budget")
        XCTAssertGreaterThan(rows.count, 0)
        for element in rows {
            let row = element as! [String: Any] // swiftlint:disable:this force_cast
            let name = row.str("name")
            let budget = TransferByteBudget(expectedBytes: row.int64("expected_bytes"))
            let admitted = row.array("chunks").map { budget.admit(($0 as! NSNumber).intValue) } // swiftlint:disable:this force_cast
            XCTAssertEqual(admitted, row.array("admitted").map { ($0 as! NSNumber).boolValue }, name) // swiftlint:disable:this force_cast
            XCTAssertEqual(budget.receivedBytes, row.int64("received_bytes"), name)
            XCTAssertEqual(budget.isComplete, row.boolVal("complete"), name)
        }
    }
}
