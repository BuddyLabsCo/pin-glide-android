package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import java.net.URI

/** Operation binding and dispatched browser identity, without authorization secrets. */
internal data class OidcBrowserTransaction(
    val id: String,
    val purpose: IdentityPurpose,
    val targetId: String?,
    val hasRecoveryBinding: Boolean,
    val browserPackage: String? = null,
    val authorizationOrigin: URI? = null
) {
    fun isRevocationFor(targetId: String): Boolean =
        purpose == IdentityPurpose.OwnerAuthentication && this.targetId == targetId &&
            !hasRecoveryBinding

    fun matches(packageName: String?, address: String?): Boolean =
        browserPackage != null && browserPackage == packageName && authorizationOrigin != null &&
            address?.let(::httpsOrigin) == authorizationOrigin
}

internal fun httpsOrigin(address: String): URI? = runCatching {
    val uri = URI(address)
    require(isHttps(address.substringBefore('#')))
    URI("https", null, uri.host, if (uri.port == -1) 443 else uri.port, null, null, null)
}.getOrNull()
