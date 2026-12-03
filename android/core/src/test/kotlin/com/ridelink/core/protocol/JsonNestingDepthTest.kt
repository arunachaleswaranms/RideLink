package com.ridelink.core.protocol

import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * SEC-001 regressions beyond the shared `envelope/` vectors.
 *
 * Before the fix, a `PING` whose payload nested 100 000 arrays deep — 200 KB, inside the frame cap
 * — threw `StackOverflowError` from kotlinx.serialization's `JsonTreeReader.readArray` (which, unlike
 * its object path, recurses once per level). That is an `Error`, not the `SerializationException`
 * `EnvelopeCodec` catches, so it escaped the control read loop on an unauthenticated connection.
 * Reproduced against the unmodified sources by the vectors before anything was changed.
 */
class JsonNestingDepthTest {
    private fun pingNesting(depth: Int): ByteArray {
        val prefix =
            """{"v":1,"type":"PING","session_id":"01ARZ3NDEKTSV4RRFFQ69G5FAV","sender_id":"b7c1e0d9a4f28356",""" +
                """"msg_id":"01ARZ3NDEKTSV4RRFFQ69G5FAW","seq":1,"sent_at_mono_us":1,"payload":{"n":"""
        return (prefix + "[".repeat(depth) + "]".repeat(depth) + "}}").toByteArray(Charsets.UTF_8)
    }

    /** Runs [body] on a thread with a deliberately small stack; an overflow there is rethrown here. */
    private fun <T> onSmallStack(body: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(body) }, "small-stack", SMALL_STACK_BYTES)
        thread.start()
        thread.join()
        return result!!.getOrThrow()
    }

    @Test
    fun deepNestingIsRejectedBeforeTheParserRecursesOnASmallStack() {
        for (depth in listOf(400, 5_000, 100_000)) {
            val result = onSmallStack { EnvelopeCodec.decode(pingNesting(depth)) }
            assertEquals(DecodeResult.Failure("malformed_frame"), result, "depth $depth")
        }
    }

    @Test
    fun aFrameAtTheLimitStillDecodesOnASmallStack() {
        // 2 + 14 = MAX_JSON_NESTING_DEPTH exactly.
        val result = onSmallStack { EnvelopeCodec.decode(pingNesting(14)) }
        assertIs<DecodeResult.Success>(result)
        assertTrue(result.versionOk)
        assertEquals("PING", result.envelope.type)
        assertIs<JsonElement>(result.envelope.payload["n"])
    }

    @Test
    fun scannerCountsOnlyStructuralBrackets() {
        fun exceeds(text: String) = JsonNestingDepth.exceeds(text, limit = 2)
        assertFalse(exceeds("""{"a":[]}"""))
        assertTrue(exceeds("""{"a":[{}]}"""))
        assertFalse(exceeds("""{"a":"[[[{{{"}"""))
        assertFalse(exceeds("""{"a":"\"[[["}"""))
        // An escaped backslash closes the string; the nesting after it is real.
        assertTrue(exceeds("""{"a":"x\\","b":[{}]}"""))
        // Non-ASCII is never mistaken for a bracket.
        assertFalse(exceeds("""{"a":"［｛”"}"""))
    }

    private companion object {
        // Well under an Android Dispatchers.IO thread's stack, so the test is the stricter of the two.
        const val SMALL_STACK_BYTES = 256L * 1024
    }
}
