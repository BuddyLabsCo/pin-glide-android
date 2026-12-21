package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderContext
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingKeyProtectionTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun loggedOutAuthorityCanReadRetainedPairingMaterialForRestoration() {
        val authority = IdentitySnapshot(
            generation = 2,
            refreshState = RefreshState.LoggedOut,
            restoration = SenderContext("account", "sender")
        )
        val pairing = OwnPairing(
            pairingId = "pairing",
            receiverId = "receiver",
            alias = "Office",
            enabled = false,
            key = ByteArray(32) { 7 }
        )
        val document = JsonObject(
            mapOf(
                "pairingsAccountId" to JsonPrimitive("account"),
                "pairingsSenderId" to JsonPrimitive("sender"),
                "pairingsRevision" to JsonPrimitive(4L),
                "pairingsListed" to JsonPrimitive(false),
                "pairings" to JsonArray(
                    listOf(json.encodeToJsonElement(pairing).jsonObject)
                )
            )
        )

        val result = json.readPairings(document, authority, SnapshotProtection())

        assertEquals(1, result.items.size)
        assertEquals(pairing.copy(key = null), result.items.single().copy(key = null))
        assertTrue(result.items.single().key!!.contentEquals(pairing.key!!))
        assertEquals(4L, result.revision)
        assertEquals(authority, result.authority)
    }
}
