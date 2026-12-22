package com.buddylabs.pinglide.platform.oidc

import java.net.URI

/** Only the dispatched browser identity and origin, without any authorization parameters. */
internal data class OidcBrowserTransaction(
    val id: String,
    val browserPackage: String? = null,
    val authorizationOrigin: URI? = null
) {
    fun matches(packageName: String?, address: String?): Boolean =
        browserPackage != null && browserPackage == packageName && authorizationOrigin != null &&
            address?.let(::httpsOrigin) == authorizationOrigin
}

internal fun httpsOrigin(address: String): URI? = runCatching {
    val uri = URI(address)
    require(isHttps(address.substringBefore('#')))
    URI("https", null, uri.host, if (uri.port == -1) 443 else uri.port, null, null, null)
}.getOrNull()
