package com.ridelink.core.model

import com.ridelink.core.protocol.AudioStateEpoch
import com.ridelink.core.protocol.VoiceSessionId
import com.ridelink.core.testutil.Vectors
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * protocol/vectors/hex-identifiers/hex_identifier_vectors.json (SEC-011): every hexadecimal
 * identifier is ASCII lowercase hex, never the Unicode Hex_Digit property. Android's `[0-9a-f]`
 * regexes already meant this; the set pins it so iOS cannot drift from it again.
 */
class HexIdentifierVectorTest {
    @TestFactory
    fun hexIdentifierVectors(): List<DynamicTest> {
        val rows = Vectors.load("hex-identifiers/hex_identifier_vectors.json").jsonObject["rows"]!!.jsonArray
        val kinds = rows.map { it.jsonObject["kind"]!!.jsonPrimitive.content }.toSet()
        assertEquals(VALIDATORS.keys, kinds, "every kind in the file has exactly one validator here")
        return rows.map { element ->
            val row = element.jsonObject
            val name = row["name"]!!.jsonPrimitive.content
            DynamicTest.dynamicTest(name) {
                val kind = row["kind"]!!.jsonPrimitive.content
                val value = row["value"]!!.jsonPrimitive.content
                val expected = row["valid"]!!.jsonPrimitive.boolean
                assertEquals(expected, VALIDATORS.getValue(kind)(value), "$kind ${if (expected) "accepts" else "refuses"} '$value'")
            }
        }
    }

    @TestFactory
    fun theFileContainsTheFullwidthCaseItExistsFor(): List<DynamicTest> =
        listOf(
            DynamicTest.dynamicTest("non-ASCII rows present and all refused") {
                val rows = Vectors.load("hex-identifiers/hex_identifier_vectors.json").jsonObject["rows"]!!.jsonArray
                val nonAscii = rows.map { it.jsonObject }.filter { row -> row["value"]!!.jsonPrimitive.content.any { it.code > 0x7F } }
                assertTrue(nonAscii.isNotEmpty())
                assertTrue(nonAscii.none { it["valid"]!!.jsonPrimitive.boolean })
            },
        )

    private companion object {
        val VALIDATORS: Map<String, (String) -> Boolean> =
            mapOf(
                "peer_id" to { v -> runCatching { PeerId(v) }.isSuccess },
                "conn_tiebreak" to { v -> runCatching { ConnTiebreak(v) }.isSuccess },
                "voice_session_id" to { v -> VoiceSessionId.parse(v) != null },
                "revision_epoch" to { v -> AudioStateEpoch.parse(v) != null },
                "identity_spki_sha256" to { v -> SpkiHash.parse(v) != null },
                "content_hash" to { v -> ContentHash.parse(v) != null },
                "quick_id" to { v -> QuickId.parse(v) != null },
                "local_entry_id" to { v -> LocalEntryId.parse(v) != null },
            )
    }
}
