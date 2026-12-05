package com.ridelink.core.transfer

import com.ridelink.core.protocol.TransferBounds
import com.ridelink.core.testutil.Vectors
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * protocol/vectors/transfer-admission/ (SEC-012, ADR-023 Amendment A8): whether an offered file may be
 * written at all, and the bytes it may then write. `RideLinkCoreTests.TransferAdmissionVectorTests`
 * replays the same file.
 */
class TransferAdmissionVectorTest {
    private val root: JsonObject = Vectors.load("transfer-admission/transfer_admission_vectors.json").jsonObject

    @Test
    fun `the constants are the ones the file pins`() {
        val constants = root["constants"]!!.jsonObject
        assertEquals(constants["max_transfer_bytes"]!!.jsonPrimitive.long, TransferBounds.MAX_TRANSFER_SIZE_BYTES)
        assertEquals(constants["storage_reserve_bytes"]!!.jsonPrimitive.long, TransferAdmission.STORAGE_RESERVE_BYTES)
    }

    @TestFactory
    fun admission(): List<DynamicTest> =
        root["admission"]!!.jsonArray.map { element ->
            val row = element.jsonObject
            DynamicTest.dynamicTest(row["name"]!!.jsonPrimitive.content) {
                val decision =
                    TransferAdmission.decide(
                        offeredSizeBytes = row["offered_size_bytes"]!!.jsonPrimitive.long,
                        manifestSizeBytes = row.optionalLong("manifest_size_bytes"),
                        availableBytes = row.optionalLong("available_bytes"),
                    )
                assertEquals(row["expect"]!!.jsonPrimitive.content, decision.name)
            }
        }

    @TestFactory
    fun byteBudget(): List<DynamicTest> =
        root["byte_budget"]!!.jsonArray.map { element ->
            val row = element.jsonObject
            DynamicTest.dynamicTest(row["name"]!!.jsonPrimitive.content) {
                val budget = TransferByteBudget(row["expected_bytes"]!!.jsonPrimitive.long)
                val admitted = row["chunks"]!!.jsonArray.map { budget.admit(it.jsonPrimitive.int) }
                assertEquals(row["admitted"]!!.jsonArray.map { it.jsonPrimitive.boolean }, admitted)
                assertEquals(row["received_bytes"]!!.jsonPrimitive.long, budget.receivedBytes)
                assertEquals(row["complete"]!!.jsonPrimitive.boolean, budget.isComplete)
            }
        }

    private fun JsonObject.optionalLong(key: String): Long? =
        this[key].let { if (it == null || it is JsonNull) null else it.jsonPrimitive.long }
}
