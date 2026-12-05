import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/ulid-identifiers/ulid_identifier_vectors.json (Phase 4B P2): every ULID identifier
/// is exactly 26 ASCII characters of uppercase Crockford base32. The pre-4B check was membership of a
/// `Set<Character>`, and `Character` equality is canonical equivalence, so U+212A KELVIN SIGN was
/// accepted as `K` where Android's `[0-9A-HJKMNP-TV-Z]` refused it. Android's `UlidIdentifierVectorTest`
/// replays the same file.
final class UlidIdentifierVectorTests: XCTestCase {
    private static let validBulkToken = String(repeating: "0", count: 64)

    /// A `TRANSFER_OFFER` whose every other field is valid, so only `transfer_id` decides.
    private static func offerAccepts(_ transferId: String) -> Bool {
        let payload: [String: JSONValue] = [
            TransferCodec.fieldTransferId: .string(transferId),
            "size_bytes": .number(10),
            "chunk_size": .number(65_536),
            "chunk_count": .number(1),
            "bulk_port": .number(4000),
            "bulk_token": .string(validBulkToken),
        ]
        if case .parsed = TransferCodec.parse(type: TransferMessageTypes.offer, payload: payload) { return true }
        return false
    }

    private static let validators: [String: @Sendable (String) -> Bool] = [
        "manifest_id": { ManifestId.parse($0) != nil },
        "transfer_id": { TransferId.parse($0) != nil },
        "queue_item_id": { phase5IsUlid($0) },
        "transfer_offer_transfer_id": { offerAccepts($0) },
    ]

    private func root() throws -> [String: Any] {
        try Vectors.loadJSON("ulid-identifiers/ulid_identifier_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
    }

    private static func scalars(_ value: String) -> String {
        value.unicodeScalars.map { String(format: "U+%04X", $0.value) }.joined(separator: " ")
    }

    func testUlidIdentifierVectors() throws {
        let rows = try root().array("rows") as! [[String: Any]] // swiftlint:disable:this force_cast
        XCTAssertEqual(Set(rows.map { $0.str("kind") }), Set(Self.validators.keys), "every kind has exactly one validator here")
        for row in rows {
            let value = row.str("value")
            guard let validate = Self.validators[row.str("kind")] else { continue }
            XCTAssertEqual(validate(value), row.boolVal("valid"), "[\(row.str("name"))] \(Self.scalars(value))")
        }
    }

    func testTheFilePinsTheAlphabetAndLengthTheValidatorsImplement() throws {
        let root = try root()
        XCTAssertEqual(root.str("alphabet"), "0123456789ABCDEFGHJKMNPQRSTVWXYZ")
        XCTAssertEqual(root.int("length"), 26)
    }

    /// The case the set exists for, asserted on scalars: Swift's `String.contains(Character)` would itself
    /// match a plain `K` against U+212A and could not tell the rows apart.
    func testTheKelvinSignCaseIsPresentAndRefusedByEveryKind() throws {
        let rows = try root().array("rows") as! [[String: Any]] // swiftlint:disable:this force_cast
        let kelvin = rows.filter { $0.str("value").unicodeScalars.contains { $0.value == 0x212A } }
        XCTAssertEqual(Set(kelvin.map { $0.str("kind") }), Set(Self.validators.keys))
        XCTAssertTrue(kelvin.allSatisfy { !$0.boolVal("valid") })
    }

    /// The precondition that made the defect possible, kept as a guard: if Swift ever stopped treating
    /// the two as equal this test would say so, and the ASCII check would still be the right one.
    func testCharacterEqualityIsCanonicalEquivalenceWhichIsWhyTheCheckIsByteBased() {
        XCTAssertEqual(Character("\u{212A}"), Character("K"))
        XCTAssertNil(Character("\u{212A}").asciiValue)
    }
}
