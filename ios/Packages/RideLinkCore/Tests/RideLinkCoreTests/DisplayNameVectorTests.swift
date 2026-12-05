import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/display-name/ (SEC-009): the one rule both platforms apply to a display name
/// another phone chose. Android's `DisplayNameVectorTest` replays the same file.
///
/// Compared scalar by scalar: Swift's `String ==` is canonical equivalence and would call an NFD and an
/// NFC spelling equal, hiding exactly the failure the NFC rows exist to catch.
final class DisplayNameVectorTests: XCTestCase {
    private func root() throws -> [String: Any] {
        try Vectors.loadJSON("display-name/display_name_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
    }

    func testConstantsAreTheOnesTheFilePins() throws {
        let constants = try root().dict("constants")
        XCTAssertEqual(constants.int("max_scalars"), DisplayNamePolicy.maxScalars)
        XCTAssertEqual(constants.str("ellipsis").unicodeScalars.first?.value, DisplayNamePolicy.ellipsis)
    }

    func testEveryRow() throws {
        let rows = try root().array("rows")
        XCTAssertGreaterThan(rows.count, 0)
        for element in rows {
            let row = element as! [String: Any] // swiftlint:disable:this force_cast
            let name = row.str("name")
            let actual = DisplayNamePolicy.sanitize(row.str("input"))
            let expected = row.str("expect")
            XCTAssertEqual(actual.unicodeScalars.map(\.value), expected.unicodeScalars.map(\.value), name)
            XCTAssertEqual(actual.unicodeScalars.count, row.int("expect_scalars"), name)
            XCTAssertEqual(
                DisplayNamePolicy.sanitize(actual).unicodeScalars.map(\.value),
                actual.unicodeScalars.map(\.value),
                "\(name): idempotent"
            )
        }
    }
}
