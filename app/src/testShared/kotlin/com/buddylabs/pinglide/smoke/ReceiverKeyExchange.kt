package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.platform.crypto.pairingCipher
import com.buddylabs.pinglide.platform.crypto.randomBytes
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.hpke.HPKE

internal class ReceiverKeyExchange(private val sessionId: String, private val receiverId: String) :
    AutoCloseable {
    private val hpke =
        HPKE(HPKE.mode_psk, HPKE.kem_P256_SHA256, HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM256)
    private val recipient = hpke.generatePrivateKey()
    private val psk = randomBytes(32)
    private val challenge = randomBytes(32)
    private var key: ByteArray? = null
    val messageKey: ByteArray get() = checkNotNull(key)
    var confirmed = false
        private set

    fun qrPayload(): String = buildJsonObject {
        put("version", 1)
        put("cryptoVersion", 1)
        put("sessionId", sessionId)
        put("receiverId", receiverId)
        put("recipientPublicKey", encode(hpke.serializePublicKey(recipient.public)))
        put("psk", encode(psk))
    }.toString()

    fun acceptInit(payload: ByteArray): ByteArray {
        check(key == null)
        val frame = frame(payload, "hpke_init")
        val context = hpke.setupPSKR(
            decode(frame, "enc", 65),
            recipient,
            "pin-glide/pairing/v1".toByteArray(Charsets.US_ASCII),
            psk,
            sessionId.toByteArray(Charsets.UTF_8)
        )
        val init = context.open(byteArrayOf(), decode(frame, "ciphertext"))
        val challengeA = try {
            val plaintext = parse(init)
            check(plaintext.text("type") == "pairing_init")
            decode(plaintext, "challengeA", 32)
        } finally {
            init.fill(0)
        }
        key = context.export("pin-glide/message-key/v1".toByteArray(Charsets.US_ASCII), 32)
        val reply = buildJsonObject {
            put("type", "key_confirmation")
            put("role", "receiver")
            put("challengeA", encode(challengeA))
            put("challengeW", encode(challenge))
        }.toString().toByteArray()
        challengeA.fill(0)
        val nonce = randomBytes(12)
        val ciphertext = try {
            pairingCipher(Cipher.ENCRYPT_MODE, messageKey, nonce, reply)
        } finally {
            reply.fill(0)
        }
        return buildJsonObject {
            put("kind", "key_confirmation")
            put("cryptoVersion", 1)
            put("nonce", encode(nonce))
            put("ciphertext", encode(ciphertext))
        }.toString().toByteArray()
    }

    fun acceptConfirmation(payload: ByteArray) {
        check(!confirmed)
        val frame = frame(payload, "key_confirmation")
        val reply = pairingCipher(
            Cipher.DECRYPT_MODE,
            messageKey,
            decode(frame, "nonce", 12),
            decode(frame, "ciphertext")
        )
        try {
            val plaintext = parse(reply)
            check(
                plaintext.text("type") == "key_confirmation" && plaintext.text("role") == "sender"
            )
            val peerChallenge = decode(plaintext, "challengeW", 32)
            try {
                check(MessageDigest.isEqual(challenge, peerChallenge))
            } finally {
                peerChallenge.fill(0)
            }
            confirmed = true
        } finally {
            reply.fill(0)
        }
    }

    override fun close() {
        psk.fill(0)
        challenge.fill(0)
        key?.fill(0)
        key = null
    }

    private fun frame(payload: ByteArray, kind: String): JsonObject = parse(payload).also {
        check(it.text("kind") == kind)
        val version = it.getValue("cryptoVersion").jsonPrimitive
        check(!version.isString && version.intOrNull == 1)
    }

    private fun parse(payload: ByteArray): JsonObject {
        check(payload.size <= 8192)
        return Json.parseToJsonElement(
            payload.decodeToString(throwOnInvalidSequence = true)
        ).jsonObject
    }

    private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.let {
        check(it.isString)
        it.content
    }

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun decode(frame: JsonObject, field: String, size: Int? = null): ByteArray =
        frame.text(field).let { text ->
            Base64.getDecoder().decode(text).also {
                check(encode(it) == text && (size == null || it.size == size))
            }
        }
}
