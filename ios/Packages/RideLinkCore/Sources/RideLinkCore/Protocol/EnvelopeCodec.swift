import Foundation

/// PROTOCOL §1. This is a defensive limit and does not move (CLAUDE.md rule 11).
public enum FrameLimits {
    public static let maxControlFrameBytes = 262_144

    /// PROTOCOL §1 (SEC-001, ADR-006 Amendment A1): the most containers — objects or arrays — any
    /// point in a control frame may sit inside, counting the envelope object itself as 1. The deepest
    /// legitimate v1 frame is `STATE_SNAPSHOT` at 5 (`payload.queue.items[]{…}`); the rest is headroom
    /// for fields a later v1 peer may add, which PROTOCOL §2 rule 1 obliges us to tolerate. Like the
    /// frame cap, it does not move to fit a message.
    public static let maxJsonNestingDepth = 16
}

/// SEC-001: a single linear pass over the raw frame that answers "does any point nest deeper than
/// the limit?" **before** the frame is handed to a recursive decoder. `JSONValue` recurses once per
/// nested container, so without this roughly a kilobyte of `[` from an unauthenticated peer
/// exhausted a 512 KiB cooperative-pool stack.
///
/// Only structural brackets count. A string is entered at an unescaped `"` and left at the next
/// unescaped `"`, where a backslash escapes exactly one byte — the same tokenisation every strict
/// JSON parser uses, so for any input the parser could walk, the depth seen here is the depth the
/// parser would reach. UTF-8 continuation bytes are all >= 0x80 and can never be mistaken for one of
/// the ASCII bytes tested. Unbalanced input is left to the parser to reject. Iterative, O(n).
/// Mirrors Android's `JsonNestingDepth` byte for byte.
enum JSONNestingDepth {
    static func exceeds(_ bytes: UnsafeRawBufferPointer, limit: Int) -> Bool {
        var depth = 0
        var inString = false
        var escaped = false
        for byte in bytes {
            if inString {
                if escaped {
                    escaped = false
                } else if byte == UInt8(ascii: "\\") {
                    escaped = true
                } else if byte == UInt8(ascii: "\"") {
                    inString = false
                }
                continue
            }
            switch byte {
            case UInt8(ascii: "\""):
                inString = true
            case UInt8(ascii: "["), UInt8(ascii: "{"):
                depth += 1
                if depth > limit { return true }
            case UInt8(ascii: "]"), UInt8(ascii: "}"):
                depth -= 1
            default:
                break
            }
        }
        return false
    }
}

public enum ProtocolVersion {
    public static let current = 1
}

public enum DecodeResult: Equatable {
    case success(envelope: Envelope, versionOk: Bool)
    case failure(errorCode: String)
}

/// Envelope encode/decode + the two structural checks that must happen before a single JSON
/// field is inspected: frame-size rejection (PROTOCOL §1) and version compatibility (PROTOCOL §2).
public enum EnvelopeCodec {
    public static let jsonDecoder: JSONDecoder = JSONDecoder()

    public static let jsonEncoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return encoder
    }()

    public static func decode(_ bytes: [UInt8]) -> DecodeResult {
        if bytes.count > FrameLimits.maxControlFrameBytes {
            return .failure(errorCode: "frame_too_large")
        }
        return decode(Data(bytes))
    }

    public static func decode(_ data: Data) -> DecodeResult {
        // SEC-001: bounded before parsing, never discovered by the decoder's own recursion. The
        // answer is the existing malformed_frame — the framing itself is intact.
        //
        // The scanner reads UTF-8, so the decoder must too. `JSONDecoder` also accepts UTF-16 and
        // UTF-32 and picks the encoding from the bytes, and in UTF-16 a character such as U+5C22
        // (bytes 22 5C) reads to a byte scanner as a quote and a backslash — enough to hide any
        // nesting that follows. Every UTF-16/UTF-32 JSON text contains a 0x00 byte (each ASCII
        // character is padded with one), and a UTF-8 JSON text never does (RFC 8259 requires a
        // control character to be escaped), so refusing 0x00 keeps the decoder on the encoding the
        // scanner read. Android decodes explicitly as UTF-8 and needs no equivalent.
        if data.contains(0) {
            return .failure(errorCode: "malformed_frame")
        }
        if data.withUnsafeBytes({ JSONNestingDepth.exceeds($0, limit: FrameLimits.maxJsonNestingDepth) }) {
            return .failure(errorCode: "malformed_frame")
        }
        do {
            let envelope = try jsonDecoder.decode(Envelope.self, from: data)
            return .success(envelope: envelope, versionOk: envelope.v == ProtocolVersion.current)
        } catch {
            return .failure(errorCode: "malformed_frame")
        }
    }

    public static func decode(_ text: String) -> DecodeResult {
        guard let data = text.data(using: .utf8) else {
            return .failure(errorCode: "malformed_frame")
        }
        return decode(data)
    }

    public static func encode(_ envelope: Envelope) throws -> Data {
        try jsonEncoder.encode(envelope)
    }

    public static func encodeToString(_ envelope: Envelope) throws -> String {
        String(data: try encode(envelope), encoding: .utf8) ?? ""
    }
}
