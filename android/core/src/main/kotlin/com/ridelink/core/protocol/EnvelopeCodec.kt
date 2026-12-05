package com.ridelink.core.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** PROTOCOL §1. This is a defensive limit and does not move (CLAUDE.md rule 11). */
object FrameLimits {
    const val MAX_CONTROL_FRAME_BYTES: Int = 262_144

    /**
     * PROTOCOL §1 (SEC-001, ADR-006 Amendment A1): the most containers — objects or arrays — any
     * point in a control frame may sit inside, counting the envelope object itself as 1. The deepest
     * legitimate v1 frame is `STATE_SNAPSHOT` at 5 (`payload.queue.items[]{…}`); the rest is headroom
     * for fields a later v1 peer may add, which PROTOCOL §2 rule 1 obliges us to tolerate. Like the
     * frame cap, it does not move to fit a message.
     */
    const val MAX_JSON_NESTING_DEPTH: Int = 16
}

/**
 * SEC-001: a single linear pass over the raw frame that answers "does any point nest deeper than
 * the limit?" **before** the frame is handed to a recursive parser. kotlinx.serialization's tree
 * reader recurses once per nested array, so without this a few hundred kilobytes of `[` from an
 * unauthenticated peer exhausted the read loop's stack.
 *
 * Only structural brackets count. A string is entered at an unescaped `"` and left at the next
 * unescaped `"`, where a backslash escapes exactly one character — the same tokenisation every
 * strict JSON parser uses, so for any input the parser could walk, the depth seen here is the depth
 * the parser would reach. Unbalanced input is left to the parser to reject. Iterative, no
 * allocation, O(n).
 */
internal object JsonNestingDepth {
    fun exceeds(
        text: CharSequence,
        limit: Int,
    ): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[', '{' -> if (++depth > limit) return true
                ']', '}' -> depth--
            }
        }
        return false
    }
}

object ProtocolVersion {
    const val CURRENT: Int = 1
}

sealed class DecodeResult {
    data class Success(
        val envelope: Envelope,
        val versionOk: Boolean,
    ) : DecodeResult()

    data class Failure(
        val errorCode: String,
    ) : DecodeResult()
}

/**
 * Envelope encode/decode + the two structural checks that must happen before a single JSON
 * field is inspected: frame-size rejection (PROTOCOL §1) and version compatibility (PROTOCOL §2).
 *
 * Deliberately permissive on unknown fields/types (PROTOCOL §2 rules 1-2) and deliberately
 * strict on type mismatches — [Json.coerceInputValues] stays false so a wrong-typed field fails
 * closed rather than silently coercing into something plausible.
 */
object EnvelopeCodec {
    val json: Json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            isLenient = false
            coerceInputValues = false
        }

    @Suppress("ReturnCount")
    fun decode(bytes: ByteArray): DecodeResult {
        // The length check happens before any attempt to interpret the bytes as text or JSON —
        // PROTOCOL §1: a length prefix over the cap is rejected without reading the body.
        if (bytes.size > FrameLimits.MAX_CONTROL_FRAME_BYTES) {
            return DecodeResult.Failure("frame_too_large")
        }
        val text =
            runCatching { bytes.toString(Charsets.UTF_8) }.getOrElse {
                return DecodeResult.Failure("malformed_frame")
            }
        return decode(text)
    }

    @Suppress("ReturnCount", "SwallowedException")
    fun decode(text: String): DecodeResult {
        // SEC-001: bounded before parsing, never discovered by the parser's own recursion. The
        // answer is the existing malformed_frame — the framing itself is intact.
        if (JsonNestingDepth.exceeds(text, FrameLimits.MAX_JSON_NESTING_DEPTH)) {
            return DecodeResult.Failure("malformed_frame")
        }
        val envelope =
            try {
                json.decodeFromString(Envelope.serializer(), text)
            } catch (malformed: SerializationException) {
                return DecodeResult.Failure("malformed_frame")
            } catch (malformed: IllegalArgumentException) {
                return DecodeResult.Failure("malformed_frame")
            }
        return DecodeResult.Success(envelope, versionOk = envelope.v == ProtocolVersion.CURRENT)
    }

    fun encode(envelope: Envelope): ByteArray = json.encodeToString(Envelope.serializer(), envelope).toByteArray(Charsets.UTF_8)

    fun encodeToString(envelope: Envelope): String = json.encodeToString(Envelope.serializer(), envelope)
}
