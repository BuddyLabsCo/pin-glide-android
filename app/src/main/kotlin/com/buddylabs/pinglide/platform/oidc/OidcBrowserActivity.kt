package com.buddylabs.pinglide.platform.oidc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.buddylabs.pinglide.app.PinGlideApplication

private const val BROWSER_REQUEST = "browser_request"

internal fun browserActivityIntent(context: Context, id: String) =
    Intent(context, OidcBrowserActivity::class.java)
        .putExtra(BROWSER_REQUEST, id)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

class OidcBrowserActivity : Activity() {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        (application as PinGlideApplication).authorization.browserResumed(
            intent.getStringExtra(BROWSER_REQUEST),
            this
        )
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        (application as PinGlideApplication).authorization.browserReturned(
            intent.getStringExtra(BROWSER_REQUEST),
            requestCode,
            this
        )
    }

    override fun onDestroy() {
        if (isFinishing) {
            (application as PinGlideApplication).authorization.browserClosed(
                intent.getStringExtra(BROWSER_REQUEST),
                this
            )
        }
        super.onDestroy()
    }
}

class OidcRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callback = intent.dataString
        intent.data = null
        if (intent.action == Intent.ACTION_VIEW && callback != null) {
            val id = (application as PinGlideApplication).authorization.redirect(callback)
            if (id != null) startActivity(browserActivityIntent(this, id))
        }
        finish()
    }
}
