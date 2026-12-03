package com.ridelink.core.security

import com.ridelink.core.testutil.Vectors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * protocol/vectors/display-name/ (SEC-009): the one rule both platforms apply to a display name
 * another phone chose. `RideLinkCoreTests.DisplayNameVectorTests` replays the same file.
 */
class DisplayNameVectorTest {
    private val root: JsonObject = Vectors.load("display-name/display_name_vectors.json").jsonObject

    @Test
    fun `the constants are the ones the file pins`() {
        val constants = root["constants"]!!.jsonObject
        assertEquals(constants["max_scalars"]!!.jsonPrimitive.int, DisplayNamePolicy.MAX_SCALARS)
        assertEquals(constants["ellipsis"]!!.jsonPrimitive.content.codePointAt(0), DisplayNamePolicy.ELLIPSIS)
    }

    @TestFactory
    fun rows(): List<DynamicTest> =
        root["rows"]!!.jsonArray.map { element ->
            val row = element.jsonObject
            val name = row["name"]!!.jsonPrimitive.content
            DynamicTest.dynamicTest(name) {
                val actual = DisplayNamePolicy.sanitize(row["input"]!!.jsonPrimitive.content)
                val expected = row["expect"]!!.jsonPrimitive.content
                assertEquals(expected.codePoints().toArray().toList(), actual.codePoints().toArray().toList(), name)
                assertEquals(row["expect_scalars"]!!.jsonPrimitive.int, actual.codePointCount(0, actual.length), name)
            }
        }

    /** A JVM string can hold an unpaired surrogate (a JSON `"\ud800"` decodes to one); Swift's cannot. */
    @Test
    fun `an unpaired surrogate is removed`() {
        val raw = "Ri" + '\uD800' + "der" + '\uDC00'
        val clean = DisplayNamePolicy.sanitize(raw)
        assertEquals("Rider", clean)
        assertFalse(clean.any { it.isSurrogate() })
    }

    @Test
    fun `sanitising is idempotent on every row`() {
        root["rows"]!!.jsonArray.forEach { element ->
            val once = DisplayNamePolicy.sanitize(element.jsonObject["input"]!!.jsonPrimitive.content)
            assertEquals(once, DisplayNamePolicy.sanitize(once))
        }
    }
}
