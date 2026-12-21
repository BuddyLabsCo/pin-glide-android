package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.pairing.PairingEntryException
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServiceContractWireTest {
    @Test
    fun v2PairingStateUsesVersionTwoAndPreservesSessionFields() {
        val frame =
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
        val state = checkNotNull(decodeSessionEvent(frame, "session"))
        assertEquals("session", state.sessionId)
        assertEquals("add_sender", state.mode)
        assertEquals("awaiting_confirmation", state.state)
        assertEquals("pairing", state.pairingId)
        assertThrows(PairingEntryException::class.java) {
            decodeSessionEvent(frame.replace(":2,", ":1,"), "session")
        }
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
        assertEquals("Display Name", profile.copy(preferredUsername = null).displayName())
        assertEquals("Display Name", profile.copy(preferredUsername = "  ").displayName())
        assertEquals(null, profile.copy(preferredUsername = " ", name = null).displayName())
        assertEquals(null, profile.copy(preferredUsername = null, name = " ").displayName())
    }
}
