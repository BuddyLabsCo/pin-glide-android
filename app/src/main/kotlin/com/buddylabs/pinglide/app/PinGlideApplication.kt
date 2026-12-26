package com.buddylabs.pinglide.app

import android.app.Application
import android.app.Service
import com.buddylabs.pinglide.BuildConfig
import com.buddylabs.pinglide.data.service.AccountSenderService
import com.buddylabs.pinglide.data.service.CredentialRenewalService
import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.data.service.OwnPairingService
import com.buddylabs.pinglide.data.service.PairingSessionService
import com.buddylabs.pinglide.data.service.ServiceAccount
import com.buddylabs.pinglide.data.service.ServiceLogin
import com.buddylabs.pinglide.data.service.ServiceSenderRevocation
import com.buddylabs.pinglide.data.service.identityCalls
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.forwarding.PairingTestMessage
import com.buddylabs.pinglide.domain.forwarding.SmsForwarding
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorization
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.ReceiverRecovery
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.crypto.PairingCryptography
import com.buddylabs.pinglide.platform.crypto.PairingQrReader
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import com.buddylabs.pinglide.platform.oidc.OidcAuthorization
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import com.buddylabs.pinglide.platform.sms.SmsLoginAlert
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

open class PinGlideApplication : Application() {
    private val identityStore by lazy { ProtectedIdentityStore(this) }
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val identityClient by lazy { serviceHttpClient(BuildConfig.DEBUG) }
    private val loginService by lazy { ServiceLogin(BuildConfig.SERVICE_URL, identityClient) }
    private val senderRevocationService by lazy {
        ServiceSenderRevocation(BuildConfig.SERVICE_URL, identityClient)
    }

    internal val authorization by lazy {
        OidcAuthorization(this, identityCalls(serviceHttpClient(debug = false)))
    }
    val credentialRenewal: CredentialRenewal by lazy {
        CredentialRenewal(
            identityStore,
            CredentialRenewalService(
                BuildConfig.SERVICE_URL,
                identityClient.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
            ),
            processScope,
            onSessionResumed = {
                SmsLoginAlert.clear(this)
                accountSession.refreshSession()
            }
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
        MessageDeliveryService(BuildConfig.SERVICE_URL, identityClient)
    }

    open val smsForwarding by lazy {
        SmsForwarding(
            identityStore,
            credentialRenewal,
            deliveryService,
            ::encryptMessage,
            permitted = {
                BuildConfig.SERVICE_URL.isNotBlank() && SetupPermissions(this).smsGranted
            }
        )
    }

    internal open fun stopSmsForeground(service: Service, flags: Int) =
        service.stopForeground(flags)

    internal fun notificationContext() = createConfigurationContext(
        resources.configuration.localized(InstallationPreferences(this).language)
    )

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

    private val serviceAccount by lazy { ServiceAccount(BuildConfig.SERVICE_URL, identityClient) }

    val accountSession: AccountSession by lazy {
        AccountSession(
            identityStore,
            credentialRenewal,
            serviceAccount,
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
            ownerChallenges = senderRevocationService
        )
    }

    private val currentSenderAuthorization by lazy {
        CurrentSenderAuthorization(
            credentialRenewal,
            serviceAccount,
            accountSession::reportAuthorizationUnavailable,
            accountSession::reportAuthorizationAvailable
        )
    }

    override fun onCreate() {
        super.onCreate()
        processScope.launch {
            credentialRenewal.recover()
            accountSession.refreshSession()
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
        deviceName = DeviceInfo(this)::senderName
    )

    fun senderRestoration() = SenderRestoration(
        store = identityStore,
        authorization = authorization,
        service = loginService,
        renewal = credentialRenewal,
        deviceName = DeviceInfo(this)::senderName
    )

    fun pairingEntry(scope: CoroutineScope) = PairingEntry(
        identityStore,
        ownPairings,
        PairingSessionService(BuildConfig.SERVICE_URL, identityClient),
        PairingQrReader(),
        credentialRenewal,
        scope,
        activation = pairingActivation,
        recovery = receiverRecovery
    )

    private val receiverRecovery by lazy {
        val sessions = PairingSessionService(BuildConfig.SERVICE_URL, identityClient)
        ReceiverRecovery(identityStore, sessions, sessions, credentialRenewal, authorization)
    }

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
