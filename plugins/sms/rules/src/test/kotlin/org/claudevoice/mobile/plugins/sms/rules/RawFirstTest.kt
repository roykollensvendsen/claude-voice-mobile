package org.claudevoice.mobile.plugins.sms.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneOffset

/**
 * A text is kept as it arrived, sealed, before it is cleaned, so a fault in the cleaning costs
 * the clean reading and never the message (#148, ADR-CVM-010). Nothing not yet cleaned is ever
 * answered, and nothing of it reaches an error's words.
 */
class RawFirstTest {
    @TempDir
    lateinit var folder: File

    private var now: Instant = Instant.parse("2026-12-07T08:00:00Z")

    /** Counts the saves, each of which seals once. */
    private class Counting : Sealer {
        var saves = 0

        override fun seal(plain: ByteArray): ByteArray {
            saves += 1
            return plain
        }

        override fun open(sealed: ByteArray) = sealed
    }

    /** Cleans as the phone does, but throws for a text that holds [poison], with the text in its words. */
    private class Failing(private val poison: String) : Cleaner {
        override fun clean(from: String, body: String, toE164: (String) -> String?): Cleaned {
            if (poison in body) throw NoClassDefFoundError("could not clean '$body' from $from")
            return Cleaner.STANDARD.clean(from, body, toE164)
        }
    }

    private fun inbox(cleaner: Cleaner = Cleaner.STANDARD, seal: Sealer = plainSeal, install: String = "inst0001") =
        Inbox(QueueFile(File(folder, "sms-queue"), seal, noFolderSync), FixedChance(install), cleaner) { now }

    private fun receive(inbox: Inbox, body: String) = inbox.receive("+4700000021", body, ZoneOffset.UTC, noCountry)

    private fun texts(inbox: Inbox) = inbox.since(null).messages.map { it.text }

    @Test
    fun `a message whose cleaning fails is still on disk, and is answered once a later version cleans it`() {
        assertThrows<CleaningFailed> { receive(inbox(Failing("Ses")), "Ses vi?") }
        val fixed = inbox(install = "inst0002")
        receive(fixed, "Kommer")
        assertEquals(listOf("Ses vi?", "Kommer"), texts(fixed))
    }

    @Test
    fun `nothing that has not been cleaned is ever answered`() {
        val inbox = inbox(Failing("Ses"))
        assertThrows<CleaningFailed> { receive(inbox, "Ses vi?") }
        val answer = inbox.since(null)
        assertTrue(answer.messages.isEmpty())
        assertEquals(0, answer.dropped)
        assertEquals(1, inbox.uncleaned)
    }

    @Test
    fun `one message that cannot be cleaned never stops the next`() {
        val inbox = inbox(Failing("poison"))
        assertThrows<CleaningFailed> { receive(inbox, "poison") }
        assertTrue(receive(inbox, "Ses vi?"))
        assertEquals(listOf("Ses vi?"), texts(inbox))
        assertEquals(1, inbox.uncleaned)
    }

    @Test
    fun `a received message takes two saves, as it arrived and then cleaned in its place`() {
        val seal = Counting()
        assertTrue(receive(inbox(seal = seal), "Ses vi?"))
        assertEquals(2, seal.saves)
        assertEquals(listOf("Ses vi?"), texts(inbox(install = "inst0002")))
    }

    @Test
    fun `a message cleaned on a later try leaves the list of the uncleaned in the same save`() {
        assertThrows<CleaningFailed> { receive(inbox(Failing("Ses")), "Ses vi?") }
        val seal = Counting()
        val fixed = inbox(seal = seal, install = "inst0002")
        receive(fixed, "Kommer")
        // Kommer as it arrived, then both cleaned and moved at once: two saves, never three.
        assertEquals(2, seal.saves)
        assertEquals(0, fixed.uncleaned)
        assertEquals(listOf("Ses vi?", "Kommer"), texts(inbox(install = "inst0003")))
    }

    @Test
    fun `an error from the cleaning carries neither the text nor the sender, nor the error that held them`() {
        val failed = assertThrows<CleaningFailed> { receive(inbox(Failing("123456")), "Koden er 123456") }
        val trace = StringWriter().also { failed.printStackTrace(PrintWriter(it)) }.toString()
        assertFalse("123456" in trace, trace)
        assertFalse("+4700000021" in trace, trace)
        assertNull(failed.cause)
        assertTrue("NoClassDefFoundError" in trace, trace)
    }

    @Test
    fun `a one-time code that cannot be cleaned is never answered, even unmasked`() {
        val inbox = inbox(Failing("123456"))
        assertThrows<CleaningFailed> { receive(inbox, "Koden er 123456") }
        receive(inbox, "Ses vi?")
        assertFalse(inbox.since(null).messages.any { "123456" in it.text })
    }

    @Test
    fun `a lost key counts the messages not yet cleaned as dropped too`() {
        assertThrows<CleaningFailed> { receive(inbox(Failing("Ses")), "Ses vi?") }
        val lost = object : Sealer {
            override fun seal(plain: ByteArray) = plain

            override fun open(sealed: ByteArray): ByteArray = throw java.security.GeneralSecurityException("gone")
        }
        assertEquals(1, inbox(seal = lost, install = "inst0002").since(null).dropped)
    }

    @Test
    fun `past the most a queue keeps, the oldest message not yet cleaned is dropped and counted`() {
        val queue = SmsQueue.fresh(FixedChance("inst0001"))
        val at = now.atOffset(ZoneOffset.UTC)
        repeat(SmsQueue.MOST_KEPT + 1) { queue.arrive("+4700000021", "poison $it", at, now) }
        assertEquals(SmsQueue.MOST_KEPT, queue.uncleaned)
        assertEquals(1, queue.since(null, now).dropped)
        queue.settle(Cleaner.STANDARD, noCountry)
        assertEquals("poison 1", queue.since(null, now).messages.first().text)
    }

    @Test
    fun `a broadcast of several messages keeps them all, even when the first cannot be cleaned`() {
        val inbox = inbox(Failing("poison"))
        val both = listOf(Arrivals.Message("+4700000021", "poison"), Arrivals.Message("+4700000022", "Ses vi?"))
        assertThrows<CleaningFailed> { inbox.receive(both, ZoneOffset.UTC, noCountry) }
        assertEquals(listOf("Ses vi?"), texts(inbox))
        assertEquals(1, inbox.uncleaned)
        assertEquals(1, inbox(install = "inst0002").uncleaned)
    }

    @Test
    fun `a message cleaned on a later try keeps its sender`() {
        assertThrows<CleaningFailed> { receive(inbox(Failing("Ses")), "Ses vi?") }
        val fixed = inbox(install = "inst0002")
        receive(fixed, "Kommer")
        assertEquals(listOf("+4700000021", "+4700000021"), fixed.since(null).messages.map { it.from })
    }

    /** Fails the [nth] save once, and lets every other through. */
    private class FailsSave(private val nth: Int) : Sealer {
        private var saves = 0

        override fun seal(plain: ByteArray): ByteArray {
            saves += 1
            if (saves == nth) throw java.io.IOException("the disk is full")
            return plain
        }

        override fun open(sealed: ByteArray) = sealed
    }

    @Test
    fun `when the save that moves a cleaned message fails once, it is tried again`() {
        assertTrue(receive(inbox(seal = FailsSave(2)), "Ses vi?"))
        val after = inbox(install = "inst0002")
        assertEquals(0, after.uncleaned)
        assertEquals(listOf("Ses vi?"), texts(after))
    }

    @Test
    fun `a queue holding the most messages not yet cleaned reads back whole`() {
        val queue = SmsQueue.fresh(FixedChance("inst0001"))
        val at = now.atOffset(ZoneOffset.UTC)
        repeat(SmsQueue.MOST_KEPT) { queue.arrive("+4700000021", "poison $it", at, now) }
        assertEquals(SmsQueue.MOST_KEPT, SmsQueue.fromBytes(queue.toBytes(), FixedChance("inst0001")).uncleaned)
    }

    @Test
    fun `a count of messages not yet cleaned that cannot be is not a queue`() {
        val good = SmsQueue.fresh(FixedChance("inst0001")).toBytes()
        for (count in listOf(-1, SmsQueue.MOST_KEPT + 1)) {
            val bytes = good.copyOf()
            // The count of those not yet cleaned is the last 4 bytes.
            java.nio.ByteBuffer.wrap(bytes).putInt(bytes.size - 4, count)
            assertThrows<java.io.IOException>("count $count") { SmsQueue.fromBytes(bytes, FixedChance("inst0001")) }
        }
    }

    @Test
    fun `one message more not yet cleaned than a queue keeps is not a queue, even when all are there`() {
        val at = now.atOffset(ZoneOffset.UTC)
        fun bytes(count: Int) = SmsQueue.fresh(FixedChance("inst0001")).apply {
            repeat(count) { arrive("+4700000021", "Ses vi?", at, now) }
        }.toBytes()
        val most = bytes(SmsQueue.MOST_KEPT)
        val one = most.size - bytes(SmsQueue.MOST_KEPT - 1).size
        // The same bytes with one message more: the count raised, and the last message twice.
        val over = most + most.copyOfRange(most.size - one, most.size)
        val countAt = bytes(0).size - 4
        java.nio.ByteBuffer.wrap(over).putInt(countAt, SmsQueue.MOST_KEPT + 1)
        assertThrows<java.io.IOException> { SmsQueue.fromBytes(over, FixedChance("inst0001")) }
    }

    @Test
    fun `a fault in cleaning a new message is thrown on even when the most are already waiting`() {
        val inbox = inbox(Failing("poison"))
        val most = List(SmsQueue.MOST_KEPT) { Arrivals.Message("+4700000021", "poison $it") }
        assertThrows<CleaningFailed> { inbox.receive(most, ZoneOffset.UTC, noCountry) }
        assertThrows<CleaningFailed> { receive(inbox, "poison again") }
    }
}
