package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.platform.crypto.PairingCryptography
import com.buddylabs.pinglide.platform.crypto.PairingQrReader
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertThrows
import org.junit.Test

class ReceiverKeyExchangeTest {
    @Test
    fun receiverAndRealSenderConfirmTheSameKey() {
        ReceiverKeyExchange("session", "receiver").use { receiver ->
            val qr = PairingQrReader().decode(receiver.qrPayload())
            try {
                PairingCryptography().start(qr).use { sender ->
                    val reply = receiver.acceptInit(sender.init)
                    val confirmation = sender.confirm(reply)
                    receiver.acceptConfirmation(confirmation)
                    check(receiver.confirmed)
                    check(sender.messageKey.contentEquals(receiver.messageKey))
                }
            } finally {
                qr.clear()
            }
        }
    }

    @Test
    fun receiverRejectsTamperedSenderConfirmation() {
        ReceiverKeyExchange("session", "receiver").use { receiver ->
            val qr = PairingQrReader().decode(receiver.qrPayload())
            try {
                PairingCryptography().start(qr).use { sender ->
                    val confirmation = sender.confirm(receiver.acceptInit(sender.init))
                    val frame = Json.parseToJsonElement(confirmation.decodeToString()).jsonObject
                    val ciphertext = Base64.getDecoder().decode(
                        frame.getValue("ciphertext").jsonPrimitive.content
                    )
                    ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
                    val tampered = JsonObject(
                        frame +
                            (
                                "ciphertext" to
                                    JsonPrimitive(Base64.getEncoder().encodeToString(ciphertext))
                                )
                    ).toString().toByteArray()
                    assertThrows(AEADBadTagException::class.java) {
                        receiver.acceptConfirmation(tampered)
                    }
                    check(!receiver.confirmed)
                }
            } finally {
                qr.clear()
            }
        }
    }
}
