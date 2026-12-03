package com.ridelink.core.model

import com.ridelink.core.protocol.TransferCodec
import com.ridelink.core.protocol.TransferMessageTypes
import com.ridelink.core.protocol.phase5IsUlid
import com.ridelink.core.testutil.Vectors
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * protocol/vectors/ulid-identifiers/ulid_identifier_vectors.json (Phase 4B P2): every ULID identifier
 * is exactly 26 ASCII characters of uppercase Crockford base32. Android's `[0-9A-HJKMNP-TV-Z]` regexes
 * always meant this; the set pins it so iOS — whose `Set<Character>` check accepted U+212A KELVIN SIGN
 * as `K` — cannot drift from it again. `RideLinkCoreTests.UlidIdentifierVectorTests` replays the file.
 */
class UlidIdentifierVectorTest {
    private val root = Vectors.load("ulid-identifiers/ulid_identifier_vectors.json").jsonObject

    @TestFactory
    fun ulidIdentifierVectors(): List<DynamicTest> {
        val rows = root["rows"]!!.jsonArray
        val kinds = rows.map { it.jsonObject["kind"]!!.jsonPrimitive.content }.toSet()
        assertEquals(VALIDATORS.keys, kinds, "every kind in the file has exactly one validator here")
        return rows.map { element ->
            val row = element.jsonObject
            val name = row["name"]!!.jsonPrimitive.content
            DynamicTest.dynamicTest(name) {
                val kind = row["kind"]!!.jsonPrimitive.content
                val value = row["value"]!!.jsonPrimitive.content
                val expected = row["valid"]!!.jsonPrimitive.boolean
                val verdict = if (expected) "accepts" else "refuses"
                assertEquals(expected, VALIDATORS.getValue(kind)(value), "$kind $verdict ${scalars(value)}")
            }
        }
    }

    @Test
    fun `the file pins the alphabet and length the validators implement`() {
        assertEquals("0123456789ABCDEFGHJKMNPQRSTVWXYZ", root["alphabet"]!!.jsonPrimitive.content)
        assertEquals(26, root["length"]!!.jsonPrimitive.int)
    }

    @Test
    fun `the Kelvin-sign case it exists for is present and refused by every kind`() {
        val kelvin =
            root["rows"]!!.jsonArray.map { it.jsonObject }.filter { row ->
                row["value"]!!.jsonPrimitive.content.contains('K')
            }
        assertEquals(VALIDATORS.keys, kelvin.map { it["kind"]!!.jsonPrimitive.content }.toSet())
        assertTrue(kelvin.none { it["valid"]!!.jsonPrimitive.boolean })
    }

    private companion object {
        const val VALID_BULK_TOKEN = "0000000000000000000000000000000000000000000000000000000000000000"

        /** A `TRANSFER_OFFER` whose every other field is valid, so only `transfer_id` decides. */
        fun offerAccepts(transferId: String): Boolean =
            TransferCodec.parse(
                TransferMessageTypes.OFFER,
                buildJsonObject {
                    put(TransferCodec.FIELD_TRANSFER_ID, JsonPrimitive(transferId))
                    put(TransferCodec.FIELD_SIZE_BYTES, JsonPrimitive(10))
                    put(TransferCodec.FIELD_CHUNK_SIZE, JsonPrimitive(65_536))
                    put(TransferCodec.FIELD_CHUNK_COUNT, JsonPrimitive(1))
                    put(TransferCodec.FIELD_BULK_PORT, JsonPrimitive(4000))
                    put(TransferCodec.FIELD_BULK_TOKEN, JsonPrimitive(VALID_BULK_TOKEN))
                },
            ) is TransferCodec.Result.Parsed

        val VALIDATORS: Map<String, (String) -> Boolean> =
            mapOf(
                "manifest_id" to { v -> ManifestId.parse(v) != null },
                "transfer_id" to { v -> TransferId.parse(v) != null },
                "queue_item_id" to { v -> phase5IsUlid(v) },
                "transfer_offer_transfer_id" to { v -> offerAccepts(v) },
            )

        fun scalars(value: String): String = value.codePoints().toArray().joinToString(" ") { "U+%04X".format(it) }
    }
}
