package org.claudevoice.mobile.capabilities.smsstore

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.Locale

/**
 * The phone's own message store (ADR-CVM-010). To `sms_send` it answers one question only: has the
 * owner sent a message to this number? It answers yes or no, and never hands back a message, a
 * list or a count. [permitted] says whether the app holds READ_SMS; this module never asks for
 * it. [sent] reads the address of every message in the sent box. [toE164] reads an address
 * written without its "+" in the phone's country, or gives null when it cannot. To the `sms`
 * plugin it gives [simReader], which reads a received national number in the SIM's country.
 */
class SmsStore(
    private val permitted: () -> Boolean,
    private val sent: () -> Sequence<String?>,
    private val toE164: (String) -> String?,
) {
    /**
     * Whether a message was sent to [e164], the number in full international form, or null when
     * the app may not read texts. Nothing is read without leave.
     */
    fun sentBefore(e164: String): Boolean? =
        if (permitted()) sent().filterNotNull().any { international(it, toE164) == e164 } else null

    companion object {
        private val GAPS = Regex("""[\s()-]+""")

        /**
         * The address as a number in full international form: as written when it starts with
         * "+", else read by [toE164]; null when it is empty or cannot be read.
         */
        fun international(address: String, toE164: (String) -> String?): String? {
            val written = GAPS.replace(address, "")
            return when {
                written.isEmpty() -> null
                written.startsWith("+") -> written
                else -> toE164(written)
            }
        }

        /**
         * The store on this phone, read each time it is asked. [country] is the two-letter country
         * an address without a code is read in, or null for none.
         */
        fun on(context: Context, country: () -> String?): SmsStore {
            val app = context.applicationContext
            return SmsStore(
                { app.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED },
                { addresses(app.contentResolver) },
                reader(country, PhoneNumberUtils::formatNumberToE164),
            )
        }

        /**
         * Reads a received number written without its "+", such as a national one, in the SIM's
         * country, or gives null when the SIM gives none (ADR-CVM-010, #144). Never the network's
         * country, which roams, and never the phone's region setting: a received number is kept
         * as a number with no mark that it was guessed.
         */
        fun simReader(context: Context): (String) -> String? {
            val telephony = context.applicationContext.getSystemService(TelephonyManager::class.java)
            return reader({ simCountry(telephony?.simCountryIso) }, PhoneNumberUtils::formatNumberToE164)
        }

        /** The SIM's two-letter country in capitals, or null when it gives none. */
        fun simCountry(iso: String?): String? = iso?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)

        /** A number read in [country] by [format]; null, and nothing read, when there is no country. */
        fun reader(country: () -> String?, format: (String, String) -> String?): (String) -> String? =
            { raw -> country()?.let { format(raw, it) } }

        private fun addresses(resolver: ContentResolver): Sequence<String?> =
            resolver.query(Telephony.Sms.Sent.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), null, null, null)
                ?.use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                .orEmpty()
                .asSequence()
    }
}
