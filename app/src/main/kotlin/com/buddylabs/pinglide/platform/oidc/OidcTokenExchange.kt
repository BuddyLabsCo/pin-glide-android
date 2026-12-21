package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal class OidcTokenExchange(private val client: Call.Factory) {
    suspend fun exchange(tokenRequest: TokenRequest): String? {
        val endpoint = tokenRequest.configuration.tokenEndpoint.toString()
        require(isHttps(endpoint))
        val form = FormBody.Builder().apply {
            add("client_id", tokenRequest.clientId)
            tokenRequest.requestParameters.forEach { (name, value) -> add(name, value) }
        }.build()
        val request = Request.Builder().url(
            endpoint
        ).header("Accept", "application/json").post(form).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(
                        IdentityAuthorizationException(unavailable = true)
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    if (response.code == 429 || response.code in 500..599) {
                        response.close()
                        continuation.resumeWithException(
                            IdentityAuthorizationException(unavailable = true)
                        )
                        return
                    }
                    val token = runCatching {
                        response.use {
                            check(it.isSuccessful)
                            val json = JSONObject(it.body.string())
                            check(!json.has("error"))
                            // AppAuth 0.11.1's asynchronous ID token parser can throw before its callback.
                            TokenResponse.Builder(
                                tokenRequest
                            ).fromResponseJson(json).build().idToken
                        }
                    }.getOrNull()
                    continuation.resume(token)
                }
            })
        }
    }
}
