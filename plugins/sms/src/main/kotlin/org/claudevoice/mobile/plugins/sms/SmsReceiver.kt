package org.claudevoice.mobile.plugins.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import org.claudevoice.mobile.capabilities.smsstore.SmsStore
import org.claudevoice.mobile.plugins.sms.rules.Arrivals
import java.time.ZoneId

/**
 * Hears each new text message, through the system's `SMS_RECEIVED` broadcast, and puts it in the
 * queue (ADR-CVM-010). It reads and does nothing else: the default text app gets every message
 * as before. The time kept is the phone's own when the broadcast came. Saving runs off the main
 * thread, while the system keeps the app alive for it.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
            .map { Arrivals.Part(it.originatingAddress, it.messageBody) }
        val zone = ZoneId.systemDefault()
        val pending = goAsync()
        Thread {
            try {
                keep(context, parts, zone)
            } catch (@Suppress("TooGenericExceptionCaught") failed: RuntimeException) {
                // A backstop: a crash here would lose the message without a trace. Only the
                // kind of failure is logged, never a sender or a text.
                Log.e(TAG, "a new message was not kept: ${failed.javaClass.name}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    // Never logs a sender or a text: only that a message could not be saved.
    private fun keep(context: Context, parts: List<Arrivals.Part>, zone: ZoneId) {
        val inbox = SmsInbox.get(context)
        // A national number is kept in E.164, read in the SIM's country (ADR-CVM-010, #144).
        val toE164 = SmsStore.simReader(context)
        // Every message of the broadcast is kept as it arrived before any is cleaned, so a fault
        // in the cleaning, thrown on as CleaningFailed with no word of a text, loses none (#148).
        val kept = try {
            inbox.receive(Arrivals.joined(parts), zone, toE164)
        } finally {
            val waiting = inbox.uncleaned
            if (waiting > 0) Log.w(TAG, "$waiting new messages wait to be cleaned")
        }
        if (!kept) Log.w(TAG, "a new message could not be saved")
    }

    private companion object {
        const val TAG = "sms"
    }
}
