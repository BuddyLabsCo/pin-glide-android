package com.buddylabs.pinglide.platform.oidc

import android.app.Activity
import android.os.Bundle
import com.buddylabs.pinglide.app.PinGlideApplication

class OidcAuthorizationActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as PinGlideApplication).oidcAuthorization.complete(
            intent,
            intent.getBooleanExtra(CANCELLED, false)
        )
        finish()
    }

    companion object {
        const val CANCELLED = "oidc_cancelled"
    }
}
