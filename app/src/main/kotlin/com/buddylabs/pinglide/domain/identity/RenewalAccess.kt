package com.buddylabs.pinglide.domain.identity

internal suspend fun <Result> CredentialRenewal.withAccessSnapshot(
    access: CredentialAccess,
    work: suspend (IdentitySnapshot) -> Result
): Result {
    val session = sessionGeneration
    val authorized = authorize(access)
    return try {
        execute(authorized, session, work)
    } catch (_: AccessExpiredException) {
        requireSession(session)
        val renewed = authorize(access, authorized.generation)
        try {
            execute(renewed, session, work)
        } catch (failure: AccessExpiredException) {
            rejectAccess(
                checkNotNull(renewed.identity),
                RefreshState.LoginRequired,
                session,
                expectedGeneration = renewed.generation
            )
            throw failure
        }
    }
}
