package org.claudevoice.mobile.plugins.sms_send.rules

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmsSendTest {
    private val timers = mutableListOf<Runnable>()
    private val sent = mutableListOf<Pair<String, String>>()
    private val outbox = Outbox(
        clock = Clock.fixed(Instant.EPOCH, ZoneId.of("UTC")),
        later = { _, task -> timers += task },
        send = { (to, text) -> sent += to to text },
        failed = {},
        tokens = { "t1" },
        mobiles = MadeUp.MOBILES,
        elapsed = { Duration.ZERO },
    )

    private fun call(tool: String, arguments: String) =
        SmsSend.call(outbox, tool, Json.parseToJsonElement(arguments).jsonObject, permitted = true)

    private fun say(reply: Reply) = when (reply) {
        is Reply.Answer -> reply.content["say"]!!.jsonPrimitive.content
        is Reply.Refused -> reply.say
    }

    @Test
    fun `a request, its confirm and the timer go through the tools to the radio`() {
        assertEquals("Draft to +4700000001: 'Hei' ${SmsSend.WAIT_FOR_ANSWER}", say(call(SmsSend.REQUEST, """{"to":"+4700000001","text":"Hei"}""")))
        assertTrue(say(call(SmsSend.CONFIRM, """{"token":"t1","version":1}""")).startsWith("Sending to +4700000001"))
        timers.single().run()
        assertEquals(listOf("+4700000001" to "Hei"), sent)
    }

    // #210: the plugin standard's sentence, word for word, so the voice stops after asking.
    private val stop =
        "After reading the question aloud, end your turn at once. Say nothing else until the owner answers."

    @Test
    fun `the request's description ends with the sentence that makes the voice wait for the owner`() {
        val request = SmsSend.TOOLS.single { it.name == SmsSend.REQUEST }
        assertTrue(request.description.endsWith(" $stop"), request.description)
        for (tool in SmsSend.TOOLS.filter { it.name != SmsSend.REQUEST }) {
            assertFalse(tool.description.contains(stop), tool.name)
        }
    }

    @Test
    fun `the read-back stops before the sentence, so the voice never reads it to the owner`() {
        val request = SmsSend.TOOLS.single { it.name == SmsSend.REQUEST }
        assertTrue(request.description.contains("Read a draft's say back to the owner word for word, up to its last sentence,"))
    }

    @Test
    fun `the request tells the voice where texts may go and that a draft runs out (#154)`() {
        val request = SmsSend.TOOLS.single { it.name == SmsSend.REQUEST }
        assertTrue(request.description.contains("Texts go only to mobile numbers in the SIM's own country."))
        assertTrue(request.description.contains("A draft runs out 15 minutes after its last change."))
    }

    @Test
    fun `a draft's say ends with the sentence that makes the voice wait for the owner`() {
        val drafted = say(call(SmsSend.REQUEST, """{"to":"+4700000001","text":"Hei"}"""))
        assertEquals("Draft to +4700000001: 'Hei' $stop", drafted)
    }

    @Test
    fun `stop goes through the tools too`() {
        call(SmsSend.REQUEST, """{"to":"+4700000001","text":"Hei"}""")
        assertEquals("Stopped, not sent.", say(call(SmsSend.CANCEL, """{"token":"t1"}""")))
    }

    @Test
    fun `an argument of the wrong kind is refused in words, and nothing is kept or sent`() {
        val wrong = listOf(
            SmsSend.REQUEST to """{"to":4700000001,"text":"Hei"}""",
            SmsSend.REQUEST to """{"to":"+4700000001","text":["Hei"]}""",
            SmsSend.CONFIRM to """{"token":1,"version":1}""",
            SmsSend.CONFIRM to """{"token":"t1","version":"1"}""",
            SmsSend.CONFIRM to """{"token":"t1","version":1.5}""",
            SmsSend.CONFIRM to """{"token":"t1","version":null}""",
            SmsSend.CANCEL to """{"token":null}""",
        )
        for ((tool, arguments) in wrong) {
            val reply = call(tool, arguments)
            assertEquals(Reply.Refused("$tool was given an argument of the wrong kind."), reply, arguments)
        }
        assertTrue(timers.isEmpty() && sent.isEmpty())
        assertEquals(Outbox.NO_DRAFT, (call(SmsSend.CANCEL, """{"token":"t1"}""") as Reply.Refused).code)
    }

    @Test
    fun `a missing or extra argument is refused by naming the ones the tool takes`() {
        assertEquals(
            Reply.Refused("sms_send_request takes exactly to, text."),
            call(SmsSend.REQUEST, """{"to":"+4700000001"}"""),
        )
        assertEquals(
            Reply.Refused("sms_send_cancel takes exactly token."),
            call(SmsSend.CANCEL, """{"token":"t1","now":true}"""),
        )
    }

    @Test
    fun `a tool the plugin does not have is refused by name, even without the permission`() {
        val reply = SmsSend.call(outbox, "sms_send_later", JsonObject(emptyMap()), permitted = false)
        assertEquals(Reply.Refused("sms_send has no tool sms_send_later."), reply)
    }

    @Test
    fun `every tool says what it does, and each sending tool requires every argument it takes and no other`() {
        for (tool in SmsSend.TOOLS.filter { it.name != SmsSend.OUTCOMES }) {
            assertTrue(tool.description.isNotBlank(), tool.name)
            assertEquals("object", tool.input["type"]!!.jsonPrimitive.content)
            assertEquals("false", tool.input["additionalProperties"]!!.jsonPrimitive.content)
            assertEquals(tool.keys, tool.input["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet())
        }
        assertEquals(
            listOf(setOf("to", "text"), setOf("token", "version"), setOf("token"), setOf("cursor")),
            SmsSend.TOOLS.map { it.keys },
        )
    }
}
