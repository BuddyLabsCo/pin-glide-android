package com.buddylabs.pinglide.platform.crypto

import com.buddylabs.pinglide.domain.forwarding.decryptDelivery
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VerificationMessageTest {
    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun encryptedSmsPreservesOriginalTextAndTimestampWithoutOtp() {
        val payload = decryptDelivery(encryptMessage(key, "Code 482913", 1_794_492_009_123L), key)

        assertEquals("verification_message", payload.getValue("type").jsonPrimitive.content)
        assertEquals("Code 482913", payload.getValue("smsText").jsonPrimitive.content)
        assertEquals(setOf("type", "smsText", "receivedAt"), payload.keys)
        assertEquals(
            "2026-11-12T14:00:09.123Z",
            payload.getValue("receivedAt").jsonPrimitive.content
        )
    }

    @Test
    fun unusableTimestampsOmitTheFieldWithoutLosingTheSms() {
        for (timestamp in listOf(
            null,
            0L,
            -1L,
            Long.MIN_VALUE,
            253_402_300_800_000L,
            Long.MAX_VALUE
        )) {
            val payload = decryptDelivery(encryptMessage(key, "Code 482913", timestamp), key)

            assertFalse(payload.containsKey("receivedAt"))
            assertEquals("Code 482913", payload.getValue("smsText").jsonPrimitive.content)
            assertEquals(setOf("type", "smsText"), payload.keys)
        }
    }

    @Test
    fun oldAndFutureTimestampsKeepTheirPrecisionAcrossTimezones() {
        val original = TimeZone.getDefault()
        try {
            for (zone in listOf("Asia/Shanghai", "America/Los_Angeles", "UTC")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                for ((timestamp, expected) in listOf(
                    1L to "1970-01-01T00:00:00.001Z",
                    1_000L to "1970-01-01T00:00:01Z",
                    1_794_492_009_120L to "2026-11-12T14:00:09.120Z",
                    253_402_300_799_999L to "9999-12-31T23:59:59.999Z"
                )) {
                    val payload = decryptDelivery(encryptMessage(key, "Message", timestamp), key)

                    assertEquals(expected, payload.getValue("receivedAt").jsonPrimitive.content)
                }
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun fixedTestMessageUsesTheSuppliedCreationTime() {
        val expected = Json.parseToJsonElement(
            """{"type":"verification_message","smsText":"【鹊信】这是一条测试短信，验证码 482913。请勿用于真实登录。","receivedAt":"2026-11-12T14:00:09.123Z"}"""
        )
        assertEquals(expected, decryptDelivery(encryptTestMessage(key, 1_794_492_009_123L), key))
    }
}
