package com.ridelink.core.security

import com.ridelink.core.testutil.Vectors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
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
 * protocol/vectors/connection-admission/ (ADR-030; SEC-002, SEC-004): the pairing-attempt limit, the
 * unauthenticated-handshake admission bound and the pre-authentication frame budget, replayed step by
 * step; and ADR-030 Amendment A2's pairing permission and window and ADR-012 Amendment A3's
 * security-alert gate. `RideLinkCoreTests.ConnectionAdmissionVectorTests` replays the same file.
 */
class ConnectionAdmissionVectorTest {
    private val root: JsonObject = Vectors.load("connection-admission/connection_admission_vectors.json").jsonObject

    @Test
    fun `the constants are the ones the file pins`() {
        val constants = root["constants"]!!.jsonObject

        fun long(key: String) = constants[key]!!.jsonPrimitive.long
        assertEquals(long("max_pairing_attempts_per_window"), ConnectionAdmission.MAX_PAIRING_ATTEMPTS_PER_WINDOW.toLong())
        assertEquals(long("pairing_attempt_window_us"), ConnectionAdmission.PAIRING_ATTEMPT_WINDOW_US)
        assertEquals(long("max_tracked_pairing_addresses"), ConnectionAdmission.MAX_TRACKED_PAIRING_ADDRESSES.toLong())
        assertEquals(long("max_pending_handshakes"), ConnectionAdmission.MAX_PENDING_HANDSHAKES.toLong())
        assertEquals(long("max_pending_handshakes_per_address"), ConnectionAdmission.MAX_PENDING_HANDSHAKES_PER_ADDRESS.toLong())
        assertEquals(long("tls_handshake_deadline_ms"), ConnectionAdmission.TLS_HANDSHAKE_DEADLINE_MS)
        assertEquals(long("handoff_deadline_ms"), ConnectionAdmission.HANDOFF_DEADLINE_MS)
        assertEquals(long("pairing_deadline_ms"), ConnectionAdmission.PAIRING_DEADLINE_MS)
        assertEquals(long("max_unproductive_pre_auth_frames"), ConnectionAdmission.MAX_UNPRODUCTIVE_PRE_AUTH_FRAMES.toLong())
        assertEquals(long("bulk_token_read_deadline_ms"), ConnectionAdmission.BULK_TOKEN_READ_DEADLINE_MS)
        assertEquals(long("pairing_mode_window_ms"), ConnectionAdmission.PAIRING_MODE_WINDOW_MS)
    }

    @Test
    fun `pairing permission (ADR-030 Amendment A2)`() {
        val all = rows("pairing_permission")
        assertEquals(4, all.size, "the table is the complete cross-product")
        all.forEach { row ->
            val stored = row["trusted_peer_stored"]!!.jsonPrimitive.boolean
            val open = row["pairing_mode_open"]!!.jsonPrimitive.boolean
            assertEquals(
                row["permits_pairing"]!!.jsonPrimitive.boolean,
                PairingPermission.permitsPairing(trustedPeerStored = stored, pairingModeOpen = open),
                "stored=$stored open=$open",
            )
        }
    }

    @TestFactory
    fun pairingModeWindow(): List<DynamicTest> =
        rows("pairing_mode_window").map { row ->
            DynamicTest.dynamicTest(row.name()) {
                val window = PairingModeWindow(row["window_us"]!!.jsonPrimitive.long)
                row.steps().forEachIndexed { index, step ->
                    when (val op = step["op"]!!.jsonPrimitive.content) {
                        "open" -> window.open(step["now_us"]!!.jsonPrimitive.long)
                        "close" -> window.close()
                        "is_open" ->
                            assertEquals(
                                step["open"]!!.jsonPrimitive.boolean,
                                window.isOpen(step["now_us"]!!.jsonPrimitive.long),
                                "step ${index + 1}",
                            )
                        else -> error("unknown op $op")
                    }
                }
            }
        }

    @TestFactory
    fun securityAlerts(): List<DynamicTest> =
        rows("security_alerts").map { row ->
            DynamicTest.dynamicTest(row.name()) {
                val gate = SecurityAlertGate()
                row.steps().forEachIndexed { index, step ->
                    val code = step["code"]?.jsonPrimitive?.content
                    val shown: Boolean? =
                        when (val op = step["op"]!!.jsonPrimitive.content) {
                            "solicited" -> gate.solicited(code!!)
                            "unsolicited" -> gate.unsolicited(code!!)
                            "dismiss" -> null.also { gate.dismiss() }
                            "new_discovery_session" -> null.also { gate.newDiscoverySession() }
                            else -> error("unknown op $op")
                        }
                    step["shown"]?.let { assertEquals(it.jsonPrimitive.boolean, shown, "shown at step ${index + 1}") }
                    assertEquals(step["current_after"]!!.jsonPrimitive.contentOrNull, gate.current, "on screen after step ${index + 1}")
                    assertEquals(
                        step["suppressed_after"]!!.jsonPrimitive.int,
                        gate.suppressedUnsolicited,
                        "suppressed after step ${index + 1}",
                    )
                }
            }
        }

    @TestFactory
    fun pairingAttempts(): List<DynamicTest> =
        rows("pairing_attempts").map { row ->
            DynamicTest.dynamicTest(row.name()) {
                val limiter =
                    PairingAttemptLimiter(
                        maxAttempts = row["max_attempts"]!!.jsonPrimitive.int,
                        windowUs = row["window_us"]!!.jsonPrimitive.long,
                        maxTrackedAddresses = row["max_tracked"]!!.jsonPrimitive.int,
                    )
                row.steps().forEachIndexed { index, step ->
                    val address = step["address"]!!.jsonPrimitive.content
                    val admitted = limiter.tryBegin(address, step["now_us"]!!.jsonPrimitive.long)
                    assertEquals(step["admitted"]!!.jsonPrimitive.boolean, admitted, "step ${index + 1} ($address)")
                    assertEquals(step["tracked_after"]!!.jsonPrimitive.int, limiter.trackedAddressCount, "tracked after step ${index + 1}")
                }
            }
        }

    @TestFactory
    fun handshakeAdmission(): List<DynamicTest> =
        rows("handshake_admission").map { row ->
            DynamicTest.dynamicTest(row.name()) {
                val admission =
                    HandshakeAdmission(
                        maxPending = row["max_pending"]!!.jsonPrimitive.int,
                        maxPerAddress = row["max_per_address"]!!.jsonPrimitive.int,
                    )
                row.steps().forEachIndexed { index, step ->
                    val address = step["address"]!!.jsonPrimitive.content
                    when (val op = step["op"]!!.jsonPrimitive.content) {
                        "admit" -> assertEquals(step["admitted"]!!.jsonPrimitive.boolean, admission.tryAdmit(address), "step ${index + 1}")
                        "release" -> admission.release(address)
                        else -> error("unknown op $op")
                    }
                    assertEquals(step["pending_after"]!!.jsonPrimitive.int, admission.pending, "pending after step ${index + 1}")
                    assertEquals(
                        step["pending_for_address_after"]!!.jsonPrimitive.int,
                        admission.pendingFor(address),
                        "pending for $address after step ${index + 1}",
                    )
                }
            }
        }

    @TestFactory
    fun preAuthenticationBudget(): List<DynamicTest> =
        rows("pre_auth_budget").map { row ->
            DynamicTest.dynamicTest(row.name()) {
                val budget = PreAuthenticationFrameBudget(row["limit"]!!.jsonPrimitive.int)
                row["close_after_each"]!!.jsonArray.forEachIndexed { index, expected ->
                    assertEquals(expected.jsonPrimitive.boolean, budget.spend(), "frame ${index + 1}")
                }
            }
        }

    private fun rows(key: String): List<JsonObject> = root[key]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.name(): String = this["name"]!!.jsonPrimitive.content

    private fun JsonObject.steps(): List<JsonObject> = this["steps"]!!.jsonArray.map { it.jsonObject }
}
