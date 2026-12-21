package com.buddylabs.pinglide.platform.oidc

import android.app.Activity
import android.content.Intent
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.AuthorizationServiceDiscovery
import org.json.JSONObject

internal fun oidcFixtureConfiguration() = AuthorizationServiceConfiguration(
    AuthorizationServiceDiscovery(
        JSONObject(
            """{"issuer":"https://id.example","authorization_endpoint":"https://id.example/authorize",
                "token_endpoint":"https://id.example/token","jwks_uri":"https://id.example/keys",
                "response_types_supported":["code"],"subject_types_supported":["public"],
                "id_token_signing_alg_values_supported":["RS256"]}"""
        )
    )
)

internal class RecordingOidcActivity : Activity() {
    val launches = mutableListOf<Pair<Intent, Int>>()
    var finished = false

    @Suppress("OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int) {
        launches += intent to requestCode
    }
    override fun finish() {
        finished = true
    }
}
