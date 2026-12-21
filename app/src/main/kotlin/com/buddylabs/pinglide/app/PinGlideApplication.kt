package com.buddylabs.pinglide.app

import android.app.Application
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.data.bailian.BailianChat
import com.buddylabs.pinglide.data.bailian.BailianCredentials
import com.buddylabs.pinglide.data.bailian.BailianOtpInference
import com.buddylabs.pinglide.data.service.AccountSenderService
import com.buddylabs.pinglide.data.service.CredentialRenewalService
import com.buddylabs.pinglide.data.service.CurrentSenderAuthorizationService
import com.buddylabs.pinglide.data.service.OwnPairingService
import com.buddylabs.pinglide.data.service.PairingSessionService
import com.buddylabs.pinglide.data.service.ProviderCredentialService
import com.buddylabs.pinglide.data.service.QqLoginService
import com.buddylabs.pinglide.data.service.ServiceAccount
import com.buddylabs.pinglide.data.service.ServiceSenderRevocation
import com.buddylabs.pinglide.data.service.TestDeliveryService
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.ProviderCredentialCache
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.forwarding.OtpExtraction
import com.buddylabs.pinglide.domain.forwarding.PairingTestMessage
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorization
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.QqAuthorization
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.crypto.PairingCryptography
import com.buddylabs.pinglide.platform.crypto.PairingQrReader
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import com.buddylabs.pinglide.platform.oidc.OidcAuthorization
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import com.buddylabs.pinglide.platform.qq.QqConnectAuthorization
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PinGlideApplication : Application() {
    val qqAuthorization by lazy { QqConnectAuthorization(this) }
    val oidcAuthorization by lazy { OidcAuthorization(this) }
    private val identityStore by lazy { ProtectedIdentityStore(this) }
    private val providerCache = ProviderCredentialCache()
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val identityClient by lazy { serviceHttpClient(BuildConfig.DEBUG) }
    private val loginService by lazy { QqLoginService(BuildConfig.SERVICE_URL, identityClient) }
    private val senderRevocationService by lazy {
        ServiceSenderRevocation(BuildConfig.SERVICE_URL, identityClient)
    }
    private val authorization = QqAuthorization {
        check(BuildConfig.SERVICE_URL.isNotBlank())
        qqAuthorization.authorize()
    }
    val credentialRenewal by lazy {
        CredentialRenewal(
            identityStore,
            CredentialRenewalService(
                BuildConfig.SERVICE_URL,
                identityClient.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
            ),
            processScope,
            onAuthorityReset = providerCache::clear
        )
    }

    private val pairingService by lazy {
        OwnPairingService(BuildConfig.SERVICE_URL, identityClient)
    }

    val ownPairings by lazy {
        OwnPairings(
            identityStore,
            pairingService,
            credentialRenewal,
            processScope
        )
    }

    private val deliveryService by lazy {
        TestDeliveryService(BuildConfig.SERVICE_URL, identityClient)
    }

    private val otpInference by lazy {
        val client = identityClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
        BailianOtpInference(
            BailianCredentials(
                identityStore,
                credentialRenewal,
                ProviderCredentialService(BuildConfig.SERVICE_URL, client),
                providerCache,
                processScope
            ),
            BailianChat(client)
        )
    }

    val smsForwarding by lazy {
        SmsForwarding(
            identityStore,
            credentialRenewal,
            deliveryService,
            ::encryptMessage,
            permitted = {
                BuildConfig.SERVICE_URL.isNotBlank() && SetupPermissions(this).smsGranted
            },
            extraction = OtpExtraction(otpInference::infer)
        )
    }

    val pairingTestMessage by lazy {
        PairingTestMessage(
            identityStore,
            credentialRenewal,
            ::encryptTestMessage,
            deliveryService
        )
    }

    internal suspend fun sendHomeTestMessage(pairingId: String) =
        pairingTestMessage.sendFromHome(pairingId, pairingService)

    val accountSession by lazy {
        AccountSession(
            identityStore,
            credentialRenewal,
            ServiceAccount(BuildConfig.SERVICE_URL, identityClient),
            processScope
        )
    }

    val accountSenders by lazy {
        AccountSenders(
            identityStore,
            credentialRenewal,
            AccountSenderService(BuildConfig.SERVICE_URL, identityClient),
            processScope
        )
    }

    val senderRevocation by lazy {
        SenderRevocation(
            identityStore,
            accountSenders,
            credentialRenewal,
            authorization,
            senderRevocationService,
            processScope,
            ownerChallenges = { identity, senderId ->
                senderRevocationService.challenge(identity, senderId)
            },
            challengeAuthorization = oidcAuthorization
        )
    }

    private val currentSenderAuthorization by lazy {
        CurrentSenderAuthorization(
            credentialRenewal,
            CurrentSenderAuthorizationService(BuildConfig.SERVICE_URL, identityClient)
        )
    }

    override fun onCreate() {
        super.onCreate()
        processScope.launch {
            credentialRenewal.recover()
            pairingActivation.recover()
            ownPairings.synchronize()
            if (ownPairings.state.value.targets.any { it.keyUsable }) {
                completeActivatedSetup()
            }
        }
    }

    fun checkCurrentSenderAuthorization() {
        processScope.launch {
            currentSenderAuthorization.check()
            pairingActivation.recover()
        }
    }

    fun explicitLogin() = ExplicitLogin(
        store = identityStore,
        authorization = authorization,
        service = loginService,
        renewal = credentialRenewal,
        deviceName = DeviceInfo(this)::senderName,
        challengeAuthorization = oidcAuthorization
    )

    fun senderRestoration() = SenderRestoration(
        store = identityStore,
        authorization = authorization,
        service = loginService,
        renewal = credentialRenewal,
        deviceName = DeviceInfo(this)::senderName,
        challengeAuthorization = oidcAuthorization
    )

    fun pairingEntry(scope: CoroutineScope) = PairingEntry(
        identityStore,
        ownPairings,
        PairingSessionService(BuildConfig.SERVICE_URL, identityClient),
        PairingQrReader(),
        credentialRenewal,
        scope,
        activation = pairingActivation
    )

    private val pairingActivation by lazy {
        PairingActivation(
            identityStore,
            ownPairings,
            PairingSessionService(BuildConfig.SERVICE_URL, identityClient),
            PairingCryptography(),
            credentialRenewal,
            onActivated = ::completeActivatedSetup
        )
    }

    private fun completeActivatedSetup() {
        val progress = SetupPreferences(this)
        if (progress.state.batteryAcknowledged && SetupPermissions(this).smsGranted) {
            progress.complete()
        }
    }
}
