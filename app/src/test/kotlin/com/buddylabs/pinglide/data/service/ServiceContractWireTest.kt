package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.generated.http.infrastructure.Serializer
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import com.buddylabs.pinglide.generated.http.model.CredentialBundle
import com.buddylabs.pinglide.generated.http.model.DeviceRevocationRequest
import com.buddylabs.pinglide.generated.http.model.LoginChallenge
import com.buddylabs.pinglide.generated.http.model.UploadItem
import com.buddylabs.pinglide.generated.wss.PairingState
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServiceContractWireTest {
    private val serviceJson = Serializer.kotlinxSerializationJson

    @Test
    fun loginChallengeAndCredentialBundleMapToSafeIdentityValues() {
        val challenge = serviceJson.decodeFromString<LoginChallenge>(
            """{
                "clientId":"pin-glide",
                "contextId":"context",
                "discoveryUrl":"https://id.example/.well-known/openid-configuration",
                "expiresAt":"2030-01-01T00:05:00Z",
                "issuer":"https://id.example",
                "nonce":"nonce"
            }"""
        )
        assertEquals("context", challenge.toServiceLoginChallenge().contextId)
        assertEquals("https://id.example", challenge.toServiceLoginChallenge().issuer)

        val bundle = serviceJson.decodeFromString<CredentialBundle>(
            """{
                "accountId":"account",
                "senderId":"sender",
                "userSession":{"token":"management","expiresAt":"2030-01-01T00:00:00Z"},
                "uploader":{"token":"upload","expiresAt":"2030-01-01T00:00:00Z"},
                "refresh":{"token":"refresh","expiresAt":"2030-01-08T00:00:00Z"}
            }"""
        )
        val identity = bundle.toSenderIdentity()
        assertEquals("account", identity.accountId)
        assertEquals("management", identity.management.token)
        assertEquals("upload", identity.upload.token)
        assertEquals("refresh", identity.refresh.token)
    }

    @Test
    fun v2PairingStateUsesVersionTwoAndPreservesSessionFields() {
        val state = serviceJson.decodeFromString<PairingState>(
            """{
                "version":2,
                "type":"pairing_state",
                "session":{
                    "sessionId":"session",
                    "receiverId":"receiver",
                    "senderId":"sender",
                    "pairingId":"pairing",
                    "mode":"add_sender",
                    "state":"awaiting_confirmation",
                    "expiresAt":"2030-01-01T00:05:00Z",
                    "senderConfirmed":false,
                    "receiverConfirmed":true
                }
            }"""
        )
        assertEquals(2L, state.version)
        assertEquals("session", state.session.sessionId)
        assertEquals("add_sender", state.session.mode.value)
        assertEquals("awaiting_confirmation", state.session.state.value)
        assertEquals("pairing", state.session.pairingId)
    }

    @Test
    fun v2UploadItemHasOnlyCiphertextRoutingFields() {
        val item = serviceJson.decodeFromString<UploadItem>(
            """{
                "ciphertext":"ciphertext",
                "cryptoVersion":1,
                "nonce":"nonce",
                "pairingId":"pairing",
                "receiverId":"receiver"
            }"""
        )
        val wire = serviceJson.parseToJsonElement(serviceJson.encodeToString(item)).jsonObject
        assertEquals(1L, item.cryptoVersion)
        assertEquals("pairing", wire.getValue("pairingId").jsonPrimitive.content)
        assertNull(wire["otp"])
    }

    @Test
    fun ownerProofRequestKeepsContextAndIdTokenWireNames() {
        val request = DeviceRevocationRequest("context", "id-token")
        val wire = serviceJson.parseToJsonElement(serviceJson.encodeToString(request)).jsonObject
        assertEquals("context", wire.getValue("contextId").jsonPrimitive.content)
        assertEquals("id-token", wire.getValue("idToken").jsonPrimitive.content)
    }

    @Test
    fun accountProfilePrefersCasdoorUsernameThenDisplayName() {
        val profile = AccountProfile(
            email = null,
            emailVerified = null,
            name = "Display Name",
            picture = null,
            preferredUsername = "username",
            sub = "account"
        )
        assertEquals("username", profile.displayName())
    }
}
