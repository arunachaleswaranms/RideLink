import Foundation

/// A minimal, Sendable, order-independent representation of an arbitrary JSON value. Used for
/// `Envelope.payload` because Swift has no built-in "any JSON object" Codable type, and the
/// envelope must tolerate unknown payload fields (PROTOCOL §2 rule 1) rather than requiring a
/// concrete shape up front.
public indirect enum JSONValue: Codable, Equatable, Sendable {
    case object([String: JSONValue])
    case array([JSONValue])
    case string(String)
    case number(Double)
    case bool(Bool)
    case null

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Double.self) {
            self = .number(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if decoder.codingPath.count >= FrameLimits.maxJsonNestingDepth {
            // SEC-001's second line: what is left is a container, and this one would sit at depth
            // `codingPath.count + 1` (the outermost value is depth 1, whether it is an envelope or a
            // bare `JSONValue`). `EnvelopeCodec` already refuses such a frame before decoding; this
            // keeps the type's own recursion bounded for any caller that does not go through it.
            // Scalars are decoded first so a scalar inside a container at the limit is still fine.
            throw DecodingError.dataCorruptedError(
                in: container,
                debugDescription: "JSON nesting exceeds \(FrameLimits.maxJsonNestingDepth)"
            )
        } else if let value = try? container.decode([JSONValue].self) {
            self = .array(value)
        } else if let value = try? container.decode([String: JSONValue].self) {
            self = .object(value)
        } else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Unsupported JSON value")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .object(let value): try container.encode(value)
        case .array(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        case .number(let value): try container.encode(value)
        case .bool(let value): try container.encode(value)
        case .null: try container.encodeNil()
        }
    }
}

public typealias JSONObject = [String: JSONValue]
