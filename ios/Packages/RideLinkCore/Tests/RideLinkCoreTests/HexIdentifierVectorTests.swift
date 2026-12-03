import Foundation
import XCTest
@testable import RideLinkCore

/// protocol/vectors/hex-identifiers/hex_identifier_vectors.json (SEC-011): every hexadecimal
/// identifier is ASCII lowercase hex, never the Unicode Hex_Digit property that
/// `Character.isHexDigit` tests — which is what let fullwidth `０-９`/`ａ-ｆ` through on iOS while
/// Android's `[0-9a-f]` refused them.
final class HexIdentifierVectorTests: XCTestCase {
    private static let validators: [String: @Sendable (String) -> Bool] = [
        "peer_id": { PeerId.parse($0) != nil },
        "conn_tiebreak": { ConnTiebreak.parse($0) != nil },
        "voice_session_id": { VoiceSessionId.parse($0) != nil },
        "revision_epoch": { AudioStateEpoch.parse($0) != nil },
        "identity_spki_sha256": { SpkiHash.parse($0) != nil },
        "content_hash": { ContentHash.parse($0) != nil },
        "quick_id": { QuickId.parse($0) != nil },
        "local_entry_id": { LocalEntryId.parse($0) != nil },
    ]

    func testHexIdentifierVectors() throws {
        let root = try Vectors.loadJSON("hex-identifiers/hex_identifier_vectors.json") as! [String: Any] // swiftlint:disable:this force_cast
        let rows = root.array("rows") as! [[String: Any]] // swiftlint:disable:this force_cast
        XCTAssertEqual(Set(rows.map { $0.str("kind") }), Set(Self.validators.keys), "every kind has exactly one validator here")

        var nonAsciiRows = 0
        for row in rows {
            let name = row.str("name")
            let value = row.str("value")
            let expected = row.boolVal("valid")
            guard let validate = Self.validators[row.str("kind")] else { continue }
            XCTAssertEqual(validate(value), expected, "[\(name)] '\(value)'")
            if !value.unicodeScalars.allSatisfy(\.isASCII) {
                nonAsciiRows += 1
                XCTAssertFalse(expected, "[\(name)] a non-ASCII value is never valid")
            }
        }
        XCTAssertGreaterThan(nonAsciiRows, 0, "the file must contain the fullwidth cases it exists for")
    }

    /// The character predicate itself, on the cases that distinguish it from `isHexDigit`.
    func testLowercaseASCIIHexDigitIsExactlySixteenCharacters() {
        let accepted = Set("0123456789abcdef")
        for scalar in (0x20 ... 0x7E).compactMap(Unicode.Scalar.init) {
            let character = Character(scalar)
            XCTAssertEqual(character.isLowercaseASCIIHexDigit, accepted.contains(character), "U+\(String(scalar.value, radix: 16))")
        }
        for permissive in ["０", "９", "ａ", "ｆ", "Ａ", "Ｆ"] as [Character] {
            XCTAssertTrue(permissive.isHexDigit, "precondition: Foundation calls \(permissive) a hex digit")
            XCTAssertFalse(permissive.isLowercaseASCIIHexDigit, "\(permissive)")
        }
        XCTAssertFalse(Character("a\u{301}").isLowercaseASCIIHexDigit)
        XCTAssertFalse(Character("\r\n").isLowercaseASCIIHexDigit)
    }
}
