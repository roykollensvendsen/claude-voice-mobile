package org.claudevoice.mobile.plugins.sms.rules

import org.claudevoice.mobile.capabilities.cursorqueue.CursorQueue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Where the queue's random parts come from: the shared queue's (ADR-CVM-007). */
typealias Chance = org.claudevoice.mobile.capabilities.cursorqueue.Chance

/** The real [Chance], from the platform's strong random source. */
typealias SecureChance = org.claudevoice.mobile.capabilities.cursorqueue.SecureChance

/** A message as the queue keeps it: masked before it was ever kept (ADR-CVM-010). */
data class Kept(
    val id: String,
    val from: String,
    val fromKind: Senders.Kind,
    val text: String,
    val cut: Boolean,
    val masked: Boolean,
    val at: OffsetDateTime,
)

/** What cleaning makes of a message as it arrived: its sender read, a code masked, its text cut. */
class Cleaned(val from: Senders.Heard, val text: String, val cut: Boolean, val masked: Boolean)

/** Cleans a message as it arrived; [STANDARD] is the phone's, and a test may put one in that throws. */
fun interface Cleaner {
    fun clean(from: String, body: String, toE164: (String) -> String?): Cleaned

    companion object {
        /**
         * The sender kept as [Senders.heard] gives it, with [toE164] for a national number;
         * whether the message is hidden is decided on the sender as it came. A kept text is cut
         * to [SmsQueue.LONGEST_TEXT].
         */
        val STANDARD = Cleaner { from, body, toE164 ->
            val heard = Senders.heard(from, toE164)
            val masked = OneTimeCodes.shown(from, body) is Shown.Hidden
            val count = body.codePointCount(0, body.length)
            val cut = !masked && count > SmsQueue.LONGEST_TEXT
            val text = when {
                masked -> OneTimeCodes.line(heard.from)
                cut -> body.substring(0, body.offsetByCodePoints(0, SmsQueue.LONGEST_TEXT))
                else -> body
            }
            Cleaned(heard, text, cut, masked)
        }
    }
}

/**
 * A text's cleaning failed. It names only the kind of fault: what the cleaning threw may hold
 * the text or the sender, so it is never kept as the cause (#148).
 */
class CleaningFailed(kind: String) : Error("a text could not be cleaned: $kind")

/** One answer of `sms_since`, before it is put into the answer's JSON. */
class Batch(val messages: List<Kept>, val cursor: String, val more: Boolean, val dropped: Int, val reset: Boolean)

/**
 * ADR-CVM-010's queue: new text messages, oldest first, until the hub has acknowledged them.
 *
 * The ids, cursors, acknowledgement, resend, drops and reset are the shared [CursorQueue]'s
 * (ADR-CVM-007): a message leaves only when a call passes back the cursor of an answer that gave
 * it, and past [MOST_KEPT] messages, or [LONGEST_KEPT], the oldest is dropped and counted. What is
 * here is the message's own: masked before it is kept, its sender cleaned, its text cut.
 */
class SmsQueue private constructor(private val queue: CursorQueue<Message>, arrived: List<Raw> = emptyList()) {
    /**
     * A message as it arrived, kept sealed in the app's own storage until it is cleaned (#148).
     * It is never answered, never logged, and never leaves the phone.
     */
    private class Raw(val from: String, val body: String, val at: OffsetDateTime, val arrived: Instant)

    private class Message(
        val from: Senders.Heard,
        val text: String,
        val cut: Boolean,
        val masked: Boolean,
        val at: OffsetDateTime,
    ) {
        fun kept(id: String) = Kept(id, from.from, from.kind, text, cut, masked, at)
    }

    private val arrived = ArrayDeque(arrived)

    /** Whether the messages kept as they arrived changed since [takeChanged] was last asked. */
    private var arrivedChanged = false

    /** How many messages the queue holds, cleaned or not: a lost key counts them all as dropped. */
    val size: Int get() = queue.size + arrived.size

    /** Mark the queue as changed again, when what [takeChanged] reported could not be saved. */
    fun markChanged() = queue.markChanged()

    /** Whether the queue changed since this was last asked, so that it must be saved. */
    fun takeChanged(): Boolean {
        val changed = queue.takeChanged() or arrivedChanged
        arrivedChanged = false
        return changed
    }

    /**
     * Keep a new message, masked first, and drop what is now too old or too many. The sender is
     * kept as [Senders.heard] gives it, with [toE164] for a national number; whether the message
     * is hidden is decided on the sender as it came. A kept text is cut to [LONGEST_TEXT].
     */
    fun add(from: String, body: String, at: OffsetDateTime, now: Instant, toE164: (String) -> String?) {
        val cleaned = Cleaner.STANDARD.clean(from, body, toE164)
        queue.add(Message(cleaned.from, cleaned.text, cleaned.cut, cleaned.masked, at), now)
    }

    /** How many messages wait, kept as they arrived, to be cleaned. */
    val uncleaned: Int get() = arrived.size

    /**
     * Keep a message as it arrived, to be cleaned by [settle]; past [MOST_KEPT] of them the
     * oldest is dropped and counted, as the queue drops its own.
     */
    fun arrive(from: String, body: String, at: OffsetDateTime, now: Instant) {
        arrived.addLast(Raw(from, body, at, now))
        if (arrived.size > MOST_KEPT) {
            arrived.removeFirst()
            queue.lost(1)
        }
        arrivedChanged = true
    }

    /**
     * Clean every message kept as it arrived, oldest first, and move each into the queue. One
     * that fails stays to be cleaned by a later try, and never stops the next. When one of the
     * [fresh] newest fails, the first such fault is thrown, as [CleaningFailed], once the others
     * are moved: a fault in cleaning a new message is never hidden, and costs only its clean
     * reading. One that failed before is only tried again.
     */
    fun settle(cleaner: Cleaner, toE164: (String) -> String?, fresh: Int = 0) {
        val waiting = arrived.toList()
        val new = waiting.takeLast(fresh).toSet()
        val faults = waiting.mapNotNull { raw -> moved(raw, cleaner, toE164)?.takeIf { raw in new } }
        faults.firstOrNull()?.let { throw CleaningFailed(it.javaClass.name) }
    }

    /**
     * Clean [raw] and move it into the queue; what the cleaning threw when it could not, else null.
     * It catches every Throwable on purpose: a message that cannot be cleaned must never stop the
     * next, and [settle] throws on what a new message's cleaning threw, by its kind only.
     */
    private fun moved(raw: Raw, cleaner: Cleaner, toE164: (String) -> String?): Throwable? =
        // Whatever the cleaning throws, the message stays as it arrived; its words are never kept.
        @Suppress("TooGenericExceptionCaught")
        try {
            val cleaned = cleaner.clean(raw.from, raw.body, toE164)
            arrived.remove(raw)
            queue.add(Message(cleaned.from, cleaned.text, cleaned.cut, cleaned.masked, raw.at), raw.arrived)
            arrivedChanged = true
            null
        } catch (fault: Throwable) {
            fault
        }

    /** The answer to `sms_since(cursor)`: passing a cursor acknowledges the answer that gave it. */
    fun since(cursor: String?, now: Instant): Batch {
        val page = queue.since(cursor, now)
        return Batch(page.items.map { it.value.kept(it.id) }, page.cursor, page.more, page.dropped, page.reset)
    }

    /** The queue as bytes, to be sealed and kept; [fromBytes] reads them back. */
    fun toBytes(): ByteArray {
        // In memory, unbuffered: nothing to flush or close.
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(FORMAT)
        queue.write(out) { to, message ->
            writeText(to, message.from.from)
            writeText(to, message.text)
            to.writeBoolean(message.cut)
            to.writeBoolean(message.masked)
            to.writeByte(message.from.kind.ordinal)
            writeTime(to, message.at)
        }
        out.writeInt(arrived.size)
        for (raw in arrived) {
            writeText(out, raw.from)
            writeText(out, raw.body)
            writeTime(out, raw.at)
            out.writeLong(raw.arrived.epochSecond)
            out.writeInt(raw.arrived.nano)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** ADR-CVM-010's limits; the shared queue's but for the text's length. */
        const val MOST_KEPT = CursorQueue.MOST_KEPT
        const val MOST_PER_ANSWER = CursorQueue.MOST_PER_ANSWER
        const val LONGEST_TEXT = 2000

        /** How many answers' cursors the phone keeps; an older one reads as never given. */
        const val CURSORS_REMEMBERED = CursorQueue.CURSORS_REMEMBERED
        val LONGEST_KEPT: Duration = CursorQueue.LONGEST_KEPT

        // UTF-8 takes at most four bytes for each of a kept text's characters.
        private const val LONGEST_TEXT_BYTES = LONGEST_TEXT * 4

        // 2 added each message's kind and whether its text was cut, and keeps drops as a total.
        // 3 adds the messages kept as they arrived, not yet cleaned, after the rest (#148). An
        // older version reads a format it does not know as a lost queue, counted as dropped.
        private const val FORMAT = 3
        private val FORMATS = setOf(2, FORMAT)

        // A message as it arrived is not yet cut, so it may be as long as one joined from the most
        // parts a message can have; this bounds only what a damaged length may ask for.
        private const val LONGEST_ARRIVED_BYTES = 1 shl 20

        private val AT = { message: Message -> message.at.toInstant() }

        /** A queue for a new install, or after the app's data was cleared. */
        fun fresh(chance: Chance) = afterLostKey(0, chance)

        /** A new queue that counts the [lost] messages a lost key took with it as dropped. */
        fun afterLostKey(lost: Int, chance: Chance) = SmsQueue(CursorQueue.afterLostKey(lost, chance, AT))

        /**
         * A queue read back from [toBytes]; an [IOException] when the bytes are not one, whatever
         * is wrong with them, so that a damaged queue is never more than a lost one.
         */
        @Throws(IOException::class)
        fun fromBytes(bytes: ByteArray, chance: Chance): SmsQueue =
            try {
                read(DataInputStream(ByteArrayInputStream(bytes)), chance)
            } catch (wrong: DateTimeException) {
                throw IOException("a time that cannot be", wrong)
            } catch (wrong: ArithmeticException) {
                throw IOException("a time that cannot be", wrong)
            }

        private fun read(input: DataInputStream, chance: Chance): SmsQueue {
            val format = input.readInt()
            if (format !in FORMATS) throw IOException("not a queue of this format")
            val queue = CursorQueue.read(input, chance, AT, ::message)
            val count = if (format == FORMAT) input.readInt() else 0
            if (count !in 0..MOST_KEPT) throw IOException("$count messages not yet cleaned")
            return SmsQueue(queue, List(count) { raw(input) })
        }

        private fun raw(input: DataInputStream): Raw {
            val from = readText(input, LONGEST_ARRIVED_BYTES)
            val body = readText(input, LONGEST_ARRIVED_BYTES)
            val at = readTime(input)
            val arrived = Instant.ofEpochSecond(input.readLong(), input.readInt().toLong())
            return Raw(from, body, at, arrived)
        }

        private fun message(input: DataInputStream): Message {
            val from = readText(input)
            val text = readText(input)
            val cut = input.readBoolean()
            val masked = input.readBoolean()
            val kind = kind(input.readByte().toInt())
            return Message(Senders.Heard(from, kind), text, cut, masked, readTime(input))
        }

        // A text by its length in bytes: a long message joined from many parts can pass the
        // 64 KB that writeUTF allows.
        private fun writeText(out: DataOutputStream, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }

        private fun kind(ordinal: Int): Senders.Kind {
            val kinds = Senders.Kind.entries
            if (ordinal !in kinds.indices) throw IOException("no sender kind $ordinal")
            return kinds[ordinal]
        }

        private fun readText(input: DataInputStream, longest: Int = LONGEST_TEXT_BYTES): String {
            val length = input.readInt()
            // No kept text is longer, so a damaged length never asks for gigabytes.
            if (length < 0 || length > longest) throw IOException("a text of $length bytes")
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }
}

/** A time as the queue keeps it: the second, the nanosecond and the offset. */
private fun writeTime(out: DataOutputStream, at: OffsetDateTime) {
    out.writeLong(at.toEpochSecond())
    out.writeInt(at.nano)
    out.writeInt(at.offset.totalSeconds)
}

/** A time [writeTime] kept. */
private fun readTime(input: DataInputStream): OffsetDateTime {
    val second = input.readLong()
    val nano = input.readInt()
    val offset = ZoneOffset.ofTotalSeconds(input.readInt())
    return OffsetDateTime.ofInstant(Instant.ofEpochSecond(second, nano.toLong()), offset)
}
