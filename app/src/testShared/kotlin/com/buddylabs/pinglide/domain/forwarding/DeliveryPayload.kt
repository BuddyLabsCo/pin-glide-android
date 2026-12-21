package com.buddylabs.pinglide.domain.forwarding

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun decryptDelivery(encrypted: DeliveryCiphertext, key: ByteArray): JsonObject {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(key, "AES"),
        GCMParameterSpec(128, Base64.getDecoder().decode(encrypted.nonce))
    )
    return Json.parseToJsonElement(
        cipher.doFinal(
            Base64.getDecoder().decode(encrypted.ciphertext)
        ).toString(Charsets.UTF_8)
    ).jsonObject
}
