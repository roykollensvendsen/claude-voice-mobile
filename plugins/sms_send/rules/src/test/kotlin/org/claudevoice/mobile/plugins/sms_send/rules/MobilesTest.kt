package org.claudevoice.mobile.plugins.sms_send.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * A text goes only to a mobile number in the SIM's own country (ADR-CVM-010, "What may be
 * drafted", #154). The numbers checked against the phone's real table are shapes only, made of
 * one digit repeated, and nothing is ever sent to them.
 */
class MobilesTest {
    private val norway = Mobiles.onThePhone { "NO" }

    @Test
    fun `a Norwegian mobile number, starting with 4 or 9, may be texted on a Norwegian SIM`() {
        assertNull(norway.refusal(listOf("+4740000000")))
        assertNull(norway.refusal(listOf("+4799999999")))
    }

    @Test
    fun `a Norwegian number outside the mobile ranges is refused, and named`() {
        // A landline, a premium or shared-cost number, a machine number, and a number too short or long.
        for (number in listOf("+4722222222", "+4782000000", "+4759000000000", "+474000000", "+47400000000")) {
            val refused = norway.refusal(listOf(number))
            assertEquals(Outbox.INVALID_RECIPIENT, refused?.code, number)
            assertEquals(
                "Not drafted: $number is not a mobile number in the SIM's own country, and texts go only to those.",
                refused?.say,
            )
        }
    }

    @Test
    fun `a foreign number is refused, even a mobile one`() {
        assertEquals(Outbox.INVALID_RECIPIENT, norway.refusal(listOf("+46700000000"))?.code)
        assertEquals(Outbox.INVALID_RECIPIENT, norway.refusal(listOf("+4540000000"))?.code)
    }

    @Test
    fun `a SIM whose country has no table, or no country, refuses every send`() {
        val say = "Not drafted: this phone sends texts only to mobile numbers in its SIM's own country, " +
            "and it has no list of those for this SIM."
        for (country in listOf("SE", null)) {
            val refused = Mobiles.onThePhone { country }.refusal(listOf("+4740000000"))
            assertEquals(say, refused?.say, "$country")
            assertEquals(Outbox.INVALID_RECIPIENT, refused?.code)
        }
    }

    @Test
    fun `the SIM's country is read when asked, so a changed SIM counts at once`() {
        var country: String? = "NO"
        val mobiles = Mobiles.onThePhone { country }
        assertNull(mobiles.refusal(listOf("+4740000000")))
        country = null
        assertEquals(Outbox.INVALID_RECIPIENT, mobiles.refusal(listOf("+4740000000"))?.code)
    }

    @Test
    fun `a group with one number not allowed is refused whole, naming each such number`() {
        val refused = norway.refusal(listOf("+4740000000", "+4722222222", "+4799999999", "+4682000000"))
        assertEquals(
            "Not drafted: +4722222222 and +4682000000 are not mobile numbers in the SIM's own country, " +
                "and texts go only to those.",
            refused?.say,
        )
    }

    @Test
    fun `Norway is the only country in the table`() {
        assertEquals(setOf("NO"), Mobiles.RANGES.keys)
    }
}
