import Foundation

/// SEC-009: what this phone does with a display name **another phone chose** — PROTOCOL §4.5's
/// `PAIR_REQUEST.display_name` and the copy of it kept in a trusted-peer record. Pure and mirrored
/// (Android's `com.ridelink.core.security.DisplayNamePolicy`), pinned by
/// `protocol/vectors/display-name/`.
///
/// A display name is **never** an authentication or authorisation signal: identity is
/// `identity_spki_sha256` (ADR-012), pairing is the six digits (PROTOCOL §4.5.1), and nothing here is
/// consulted by either. The name exists so a person can tell two paired phones apart, which is exactly
/// why it must not be able to rewrite the screen it appears on.
///
/// The rule, in order, over Unicode **scalar values** (not UTF-16 units, not grapheme clusters, which
/// differ between Swift, the JVM and Python):
///
/// 1. Line breaks, tabs and Unicode space separators become one ASCII space (`spaceLike`).
/// 2. Invisible and layout-changing scalars are removed (`removedRanges`): C0/C1 controls and DEL, every
///    bidirectional embedding, override, isolate and mark, zero-width and invisible format characters,
///    Hangul fillers, interlinear annotation marks, the tag block and the noncharacters U+FFFE/U+FFFF.
///    ZWJ (U+200D) and ZWNJ (U+200C) are **kept** — Persian, Indic scripts and emoji need them.
/// 3. Runs of spaces collapse to one; leading and trailing spaces go.
/// 4. At most `maxScalars` scalars, counted as sent: a longer name keeps its first `maxScalars - 1`,
///    drops any trailing space/ZWJ/ZWNJ the cut left dangling, and ends in "…".
///
/// **No Unicode normalisation** (ADR-012 Amendment A7, Phase 4B P1). Amendment A5 applied NFC with
/// `precomposedStringWithCanonicalMapping`, which disagreed with the JVM's `Normalizer` on about a fifth of
/// a differential fuzz and was not even idempotent (it composed old-Hangul U+1101 U+1176 into the
/// unrelated syllable U+B098, and reordered U+0F73's marks differently on a second pass). NFC protected
/// nothing: a display name is never compared, and a decomposed spelling renders as the precomposed one.
/// Every step is now a lookup in the explicit lists below, so the result depends on no platform's Unicode
/// tables and `sanitize(sanitize(x)) == sanitize(x)` by construction.
///
/// Everything else passes untouched. An explicit scalar list rather than a general-category lookup,
/// because category tables move with the Unicode version and a name must sanitise identically on both
/// phones.
///
/// **Comparing two results with `==` is not enough in a test**: Swift's `String` equality is canonical
/// equivalence, so it would call a decomposed and a precomposed spelling equal. Compare `unicodeScalars`.
/// For the same reason nothing here converts to `String` between steps: the scalars are carried as
/// scalars from input to output.
public enum DisplayNamePolicy {
    public static let maxScalars = 64
    public static let ellipsis: UInt32 = 0x2026
    private static let space: UInt32 = 0x20
    private static let zwnj: UInt32 = 0x200C
    private static let zwj: UInt32 = 0x200D

    private static let spaceLike: Set<UInt32> = {
        var set: Set<UInt32> = [0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x85, 0xA0, 0x1680, 0x202F, 0x205F, 0x2028, 0x2029, 0x3000]
        for scalar in UInt32(0x2000)...UInt32(0x200A) { set.insert(scalar) }
        return set
    }()

    private static let removedRanges: [ClosedRange<UInt32>] = [
        0x00...0x1F, // C0 controls not already mapped to a space
        0x7F...0x9F, // DEL and the C1 controls
        0xAD...0xAD, // soft hyphen
        0x061C...0x061C, // ARABIC LETTER MARK
        0x115F...0x1160, // Hangul choseong/jungseong fillers
        0x180E...0x180E, // MONGOLIAN VOWEL SEPARATOR
        0x200B...0x200B, // ZERO WIDTH SPACE
        0x200E...0x200F, // LRM, RLM
        0x202A...0x202E, // LRE, RLE, PDF, LRO, RLO
        0x2060...0x2064, // WORD JOINER and the invisible operators
        0x2066...0x2069, // LRI, RLI, FSI, PDI
        0x206A...0x206F, // deprecated format characters
        0x3164...0x3164, // HANGUL FILLER
        0xD800...0xDFFF, // surrogates (unrepresentable in a Swift String; kept for parity)
        0xFEFF...0xFEFF, // ZERO WIDTH NO-BREAK SPACE / BOM
        0xFFA0...0xFFA0, // HALFWIDTH HANGUL FILLER
        0xFFF9...0xFFFB, // interlinear annotation marks
        0xFFFE...0xFFFF, // noncharacters
        0xE0000...0xE007F, // the tag block
    ]

    public static func isRemoved(_ scalar: UInt32) -> Bool {
        removedRanges.contains { $0.contains(scalar) }
    }

    /// The sanitised form of a peer-chosen name. Never traps; linear in the input.
    public static func sanitize(_ raw: String) -> String {
        var mapped = String.UnicodeScalarView()
        for scalar in raw.unicodeScalars {
            if spaceLike.contains(scalar.value) {
                mapped.append(" ")
            } else if !isRemoved(scalar.value) {
                mapped.append(scalar)
            }
        }
        var collapsed: [Unicode.Scalar] = []
        for scalar in mapped {
            if scalar.value == space, collapsed.last.map({ $0.value == space }) ?? true { continue }
            collapsed.append(scalar)
        }
        while collapsed.last?.value == space { collapsed.removeLast() }
        if collapsed.count <= maxScalars { return string(collapsed) }
        var kept = Array(collapsed.prefix(maxScalars - 1))
        while let last = kept.last?.value, last == space || last == zwj || last == zwnj { kept.removeLast() }
        kept.append(Unicode.Scalar(ellipsis)!) // swiftlint:disable:this force_unwrapping
        return string(kept)
    }

    private static func string(_ scalars: [Unicode.Scalar]) -> String {
        var view = String.UnicodeScalarView()
        view.append(contentsOf: scalars)
        return String(view)
    }
}
