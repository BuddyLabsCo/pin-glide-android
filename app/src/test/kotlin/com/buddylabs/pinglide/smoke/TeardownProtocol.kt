package com.buddylabs.pinglide.smoke

import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest

/** Exercise the real product coordinators and generated clients at the Service boundary. */
internal class TeardownProtocol(private val failReceiverRevocation: Boolean = false) :
    PairingProtocol() {
    var removed = false
        private set
    var receiverRevoked = false
        private set
    var senderRevoked = false
        private set
    var receiverProvisionRequests = 0
        private set
    val receiverProvisioned get() = receiverProvisionRequests != 0
    var receiverRevocationAttempts = 0
        private set
    var hidePairing = false
    private val probes = mutableSetOf<String>()
    val receiverProbed get() = probes.containsAll(
        listOf("add_sender", "recover_receiver", "receiver_socket", "receiver_delivery")
    )
    val senderProbed get() = probes.containsAll(
        listOf("sender_pairing", "sender_socket", "sender_delivery")
    )

    override fun dispatch(request: RecordedRequest): MockResponse {
        val token = request.headers["Authorization"]
        if (senderRevoked && token == "Bearer test-management") {
            return rejectSender(request)
        }
        return when (request.target) {
            "/v2/self/receivers" -> listReceivers(request)

            "/v2/self/pairings/pairing" -> removePairing(request)

            "/v2/auth/owner/init" -> challenge(request)

            "/v2/devices/receiver/revoke" -> revoke(request, "receiver")

            "/v2/devices/sender/revoke" -> revoke(request, "sender")

            "/v2/self/senders" -> {
                check(token == "Bearer test-management")
                json(
                    200,
                    """{"items":[{"senderId":"sender","deviceName":"Smoke Sender","state":"active","createdAt":"2026-01-01T00:00:00Z","revokedAt":null}]}"""
                )
            }

            "/v2/pairing-sessions" -> createSession(request)

            "/v2/receiver/events" -> receiverEvents(request)

            "/v2/messages" -> delivery(request)

            else -> super.dispatch(request)
        }
    }

    private fun listReceivers(request: RecordedRequest): MockResponse =
        if (removed || hidePairing) json(200, """{"items":[]}""") else super.dispatch(request)

    private fun receiverEvents(request: RecordedRequest): MockResponse {
        if (!receiverRevoked) return super.dispatch(request)
        check(request.headers["Authorization"] == "Bearer receiver-credential")
        probes.add("receiver_socket")
        return problem(401, "credential_invalid")
    }

    private fun rejectSender(request: RecordedRequest): MockResponse {
        val path = request.target.orEmpty()
        if (path.startsWith("/v2/pairing-sessions/")) {
            when {
                path.endsWith("/authorize") -> probes.add("sender_pairing")
                path.endsWith("/events") -> probes.add("sender_socket")
            }
        }
        return problem(409, "device_registration_revoked")
    }

    private fun removePairing(request: RecordedRequest): MockResponse {
        if (request.method != "DELETE") return super.dispatch(request)
        check(
            request.headers["Authorization"] == "Bearer test-management" && !receiverRevoked &&
                !senderRevoked
        )
        removed = true
        if (deliveryConnected) {
            check(
                runBlocking { deliverySocket.await() }.send(
                    """{"version":2,"type":"pairing_removed","senderId":"sender","pairingId":"pairing"}"""
                )
            )
        }
        return MockResponse(code = 204)
    }

    private fun createSession(request: RecordedRequest): MockResponse {
        val mode = body(request).getValue("mode").jsonPrimitive.content
        if (!receiverRevoked) {
            return if (mode ==
                "new_receiver"
            ) {
                receiverProvisionRequests++
                super.dispatch(request)
            } else {
                problem(503, "service_unavailable")
            }
        }
        probes.add(mode)
        check(body(request).getValue("receiverId").jsonPrimitive.content == "receiver")
        return when (mode) {
            "add_sender" -> {
                check(request.headers["Authorization"] == "Bearer receiver-credential")
                problem(401, "credential_invalid")
            }

            "recover_receiver" -> problem(404, "resource_not_found")

            else -> error("Unexpected session mode")
        }
    }

    private fun challenge(request: RecordedRequest): MockResponse {
        check(request.headers["Authorization"] == "Bearer test-management")
        val fields = body(request)
        check(fields.getValue("operation").jsonPrimitive.content == "revoke_device")
        val target = fields.getValue("deviceId").jsonPrimitive.content
        check(target in setOf("receiver", "sender"))
        return json(
            200,
            """{"clientId":"pin-glide","contextId":"$target-context","issuer":"https://id.example","discoveryUrl":"https://id.example/.well-known/openid-configuration","nonce":"$target-nonce","expiresAt":"${Instant.now().plusSeconds(
                240
            )}"}"""
        )
    }

    private fun revoke(request: RecordedRequest, target: String): MockResponse {
        check(request.headers["Authorization"] == "Bearer test-management")
        check(
            body(request) ==
                Json.parseToJsonElement(
                    """{"contextId":"$target-context","idToken":"proof-$target-context"}"""
                )
        )
        check(!redeemed || removed || hidePairing)
        if (target == "receiver") {
            check(receiverClaimed && !senderRevoked)
            receiverRevocationAttempts++
            if (failReceiverRevocation) return problem(503, "service_unavailable")
            receiverRevoked = true
            if (deliveryConnected) {
                val socket = runBlocking { deliverySocket.await() }
                check(
                    socket.send("""{"version":2,"type":"device_revoked","receiverId":"receiver"}""")
                )
                check(socket.close(1008, "policy_violation"))
            }
        } else {
            check(!receiverProvisioned || receiverRevoked || failReceiverRevocation)
            senderRevoked = true
        }
        return MockResponse(code = 204)
    }

    private fun delivery(request: RecordedRequest): MockResponse {
        check(request.headers["Authorization"] == "Bearer test-upload")
        if (senderRevoked) {
            probes.add("sender_delivery")
            return problem(409, "device_registration_revoked")
        }
        check(removed || receiverRevoked)
        probes.add("receiver_delivery")
        val id = body(request).getValue("messageId").jsonPrimitive.content
        return json(
            207,
            """{"messageId":"$id","requestId":"request","results":[{"index":0,"receiverId":"receiver","status":"rejected","error":{"code":"receiver_not_authorized","detail":"Rejected"}}]}"""
        )
    }

    private fun body(request: RecordedRequest) =
        Json.parseToJsonElement(checkNotNull(request.body).utf8()).jsonObject

    private fun json(status: Int, body: String) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "application/json").body(body).build()

    private fun problem(status: Int, code: String) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "application/problem+json")
        .body(
            """{"status":$status,"code":"$code","detail":"Rejected","requestId":"request","title":"Rejected","type":"/problems/$code"}"""
        )
        .build()
}
