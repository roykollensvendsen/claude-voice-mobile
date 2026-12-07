package org.claudevoice.mobile.plugins.sms_send.rules

import java.time.Clock
import java.time.Duration

/**
 * The tests' own table of numbers a text may go to: the made-up +47 00 range no one is given,
 * on a Norwegian SIM. The phone's real table, Norway's mobile ranges, would refuse every one of
 * them, so the tests never need a number that could be someone's.
 */
object MadeUp {
    val MOBILES = Mobiles(mapOf("NO" to Regex("\\+4700[0-9]{6}"))) { "NO" }

    /** Forward-only time that moves with a test's own [clock], for tests that never set it back. */
    fun uptime(clock: Clock): () -> Duration = { Duration.ofMillis(clock.millis()) }
}
