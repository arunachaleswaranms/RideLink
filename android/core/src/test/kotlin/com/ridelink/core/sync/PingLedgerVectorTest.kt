package com.ridelink.core.sync

import com.ridelink.core.testutil.Vectors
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
import kotlin.test.assertTrue

/**
 * protocol/vectors/keepalive/ (STATUS §4 problem 158, ADR-031 §3): keepalive `PONG` correlation, replayed
 * step by step. `RideLinkCoreTests.PingLedgerVectorTests` replays the same file.
 */
class PingLedgerVectorTest {
    private val root: JsonObject = Vectors.load("keepalive/ping_ledger_vectors.json").jsonObject

    @Test
    fun `the constants are the ones the file pins`() {
        val constants = root["constants"]!!.jsonObject
        assertEquals(constants["retention_us"]!!.jsonPrimitive.long, PingLedger.RETENTION_US)
        assertEquals(constants["capacity"]!!.jsonPrimitive.int, PingLedger.CAPACITY)
        // Retention is PROTOCOL §1's loss threshold by definition, not by coincidence.
        assertEquals(constants["keepalive_lost_threshold_us"]!!.jsonPrimitive.long, PingLedger.RETENTION_US)
    }

    @TestFactory
    fun cases(): List<DynamicTest> {
        val all = root["cases"]!!.jsonArray.map { it.jsonObject }
        assertTrue(all.size >= 13, "every case the generator writes is replayed")
        return all.map { case ->
            DynamicTest.dynamicTest(case["name"]!!.jsonPrimitive.content) {
                val ledger = PingLedger()
                case["steps"]!!.jsonArray.map { it.jsonObject }.forEachIndexed { index, step ->
                    val at = "step ${index + 1}"
                    when (val op = step["op"]!!.jsonPrimitive.content) {
                        "issue" ->
                            assertEquals(
                                step["expect_t1"]!!.jsonPrimitive.long,
                                ledger.issue(step["proposed_t1"]!!.jsonPrimitive.long, step["now_us"]!!.jsonPrimitive.long),
                                "t1 at $at",
                            )
                        "pong" ->
                            assertEquals(
                                step["expect_matched"]!!.jsonPrimitive.boolean,
                                ledger.match(step["t1"]!!.jsonPrimitive.long, step["now_us"]!!.jsonPrimitive.long),
                                "matched at $at",
                            )
                        "clear" -> ledger.clear()
                        else -> error("unknown op $op")
                    }
                    assertEquals(step["expect_size"]!!.jsonPrimitive.int, ledger.size, "held after $at")
                }
            }
        }
    }
}
