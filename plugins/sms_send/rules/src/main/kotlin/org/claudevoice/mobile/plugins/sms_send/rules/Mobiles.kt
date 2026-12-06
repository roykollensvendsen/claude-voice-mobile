package org.claudevoice.mobile.plugins.sms_send.rules

/**
 * Which numbers a text may go to (ADR-CVM-010, "What may be drafted", #154): only a mobile number
 * in the SIM's own country, from [ranges], one pattern per country by its two capital letters. A
 * SIM whose country has no pattern, or that gives no country, refuses every send. [simCountry] is
 * asked on every check, so a changed SIM counts at once.
 */
class Mobiles(private val ranges: Map<String, Regex>, private val simCountry: () -> String?) {
    /** Why [numbers], all in E.164, may not be texted, naming each that may not; null when all may. */
    fun refusal(numbers: List<String>): Reply.Refused? {
        val range = simCountry()?.let { ranges[it] }
        val outside = range?.let { numbers.filterNot(it::matches) }
        val say = when {
            outside == null -> NO_TABLE
            outside.isEmpty() -> null
            outside.size == 1 -> "Not drafted: ${outside.single()} is not a mobile number $ONLY"
            else -> "Not drafted: ${outside.joinToString(" and ")} are not mobile numbers $ONLY"
        }
        return say?.let { Reply.Refused(it, Outbox.INVALID_RECIPIENT) }
    }

    companion object {
        /**
         * The countries a text may go to, and their mobile numbers: Norway alone, at first (#154).
         * A Norwegian mobile number is 8 digits starting with 4 or 9; landlines, premium and
         * shared-cost numbers and machine numbers all start otherwise.
         */
        val RANGES: Map<String, Regex> = mapOf("NO" to Regex("\\+47[49][0-9]{7}"))

        /** The phone's table, for the SIM's country as [simCountry] gives it. */
        fun onThePhone(simCountry: () -> String?) = Mobiles(RANGES, simCountry)

        private const val ONLY = "in the SIM's own country, and texts go only to those."
        private const val NO_TABLE =
            "Not drafted: this phone sends texts only to mobile numbers in its SIM's own country, " +
                "and it has no list of those for this SIM."
    }
}
