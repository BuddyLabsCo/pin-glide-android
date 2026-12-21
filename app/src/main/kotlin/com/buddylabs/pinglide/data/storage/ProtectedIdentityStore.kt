package com.buddylabs.pinglide.data.storage

import android.content.Context
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LogoutStore
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingSnapshot
import com.buddylabs.pinglide.domain.pairing.PairingStore
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class ProtectedIdentityStore internal constructor(
    directory: File,
    private val protection: SnapshotProtection
) : IdentityStore,
    LogoutStore,
    PairingStore {
    constructor(context: Context) : this(context.noBackupFilesDir, SnapshotProtection())

    private val file = File(directory, "identity.snapshot")
    private val logoutMarker = File(directory, "identity.logged-out")
    private val writer = writers.computeIfAbsent(file.canonicalPath) { Mutex() }
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun readPairings(): PairingSnapshot = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (document, authority, alias) = load()
                if (authority.refreshState == RefreshState.LoggedOut) {
                    return@storageOperation PairingSnapshot(authority)
                }
                val current = pairings(document, authority)
                val retained = current.items + current.provisional
                if (retained.any { !it.keyUsable && (it.enabled || !it.keyFailed) }) {
                    val items = retained.map {
                        if (it.keyUsable) it else it.copy(enabled = false, keyFailed = true)
                    }
                    val next = pairingDocument(document, current, items, current.listed)
                    persist(next, alias, LoginAttempt())
                    pairings(next, authority)
                } else {
                    current
                }
            }
        }
    }

    override suspend fun reconcile(expected: PairingSnapshot, items: List<RemotePairing>): Boolean =
        updatePairings(expected, listed = true) { current ->
            items.map { remote ->
                val local = (current.items + current.provisional).find {
                    it.pairingId == remote.pairingId
                }
                require(local == null || local.receiverId == remote.receiverId)
                local?.copy(alias = remote.alias, provisionalSessionId = null)
                    ?: OwnPairing(remote.pairingId, remote.receiverId, remote.alias)
            }
        }

    override suspend fun select(
        expected: PairingSnapshot,
        pairingId: String,
        enabled: Boolean
    ): Boolean = updatePairings(expected, listed = expected.listed) { current ->
        current.items.map {
            if (it.pairingId == pairingId) it.copy(enabled = enabled && it.keyUsable) else it
        }
    }

    override suspend fun saveProvisional(expected: PairingSnapshot, pairing: OwnPairing): Boolean =
        updatePairings(expected, expected.listed) { current ->
            require(pairing.provisionalSessionId != null && pairing.keyUsable)
            val retained = current.items + current.provisional
            require(retained.none { it.pairingId == pairing.pairingId })
            require(current.items.none { it.receiverId == pairing.receiverId })
            current.items + pairing
        }

    override suspend fun reserveEncryption(expected: PairingSnapshot, pairingId: String): Boolean =
        updatePairings(expected, expected.listed, advanceRevision = false) { current ->
            val target = current.items.single { it.pairingId == pairingId }
            require(target.keyUsable && target.encryptions in 2 until 4294967296L)
            current.items.map {
                if (it.pairingId == pairingId) it.copy(encryptions = it.encryptions + 1) else it
            }
        }

    private suspend fun updatePairings(
        expected: PairingSnapshot,
        listed: Boolean,
        advanceRevision: Boolean = true,
        transform: (PairingSnapshot) -> List<OwnPairing>
    ): Boolean = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (document, authority, alias) = load()
                if (authority.generation != expected.authority.generation ||
                    authority.identity == null || authority.refreshState.closesRegistration ||
                    authority.refreshState != expected.authority.refreshState ||
                    authority.identity.accountId != expected.authority.identity?.accountId ||
                    authority.identity.senderId != expected.authority.identity.senderId
                ) {
                    return@storageOperation false
                }
                val current = pairings(document, authority)
                if (current.revision != expected.revision) return@storageOperation false
                persist(
                    pairingDocument(document, current, transform(current), listed, advanceRevision),
                    alias,
                    LoginAttempt()
                )
            }
        }
    }

    private fun pairings(document: JsonObject, authority: IdentitySnapshot): PairingSnapshot {
        val items = document["pairings"]?.jsonArray?.map { entry ->
            json.readPairing(document, entry.jsonObject, protection)
        }.orEmpty()
        return PairingSnapshot(
            authority,
            document["pairingsRevision"]?.jsonPrimitive?.long ?: 0,
            document["pairingsListed"]?.jsonPrimitive?.boolean ?: false,
            items.filter { it.provisionalSessionId == null },
            items.filter { it.provisionalSessionId != null }
        )
    }

    private fun pairingDocument(
        document: JsonObject,
        current: PairingSnapshot,
        items: List<OwnPairing>,
        listed: Boolean,
        advanceRevision: Boolean = true
    ): JsonObject {
        val originals = document["pairings"]?.jsonArray?.associateBy {
            it.jsonObject.getValue("pairingId").jsonPrimitive.content
        }.orEmpty()
        return JsonObject(
            document + mapOf(
                "pairingsAccountId" to JsonPrimitive(current.authority.identity?.accountId),
                "pairingsSenderId" to JsonPrimitive(current.authority.identity?.senderId),
                "pairingsRevision" to
                    JsonPrimitive(Math.addExact(current.revision, if (advanceRevision) 1 else 0)),
                "pairingsListed" to JsonPrimitive(listed),
                "pairings" to JsonArray(
                    (
                        items + current.provisional.filter { pending ->
                            items.none { it.pairingId == pending.pairingId }
                        }
                        ).map {
                        JsonObject(
                            originals[it.pairingId]?.jsonObject.orEmpty() +
                                json.encodeToJsonElement(it).jsonObject.let { fields ->
                                    if (it.key == null) fields - "key" else fields
                                }
                        )
                    }
                )
            )
        )
    }

    override suspend fun read(): IdentitySnapshot = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation { load().second }
        }
    }

    override suspend fun logout(): RefreshCredential? = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (document, original, alias) = load(applyLogout = false)
                if (original.refreshState.closesRegistration) return@storageOperation null
                if (logoutMarker.appliesSwitchTo(original)) {
                    val switched = original.loggedOut().copy(restoration = null)
                    check(persist(json.registrationDocument(switched), null, LoginAttempt()))
                    return@storageOperation null
                }
                val next = original.loggedOut()
                logoutMarker.markLogout(next)
                check(persist(json.logoutDocument(document, next), alias, LoginAttempt()))
                original.identity?.refresh
            }
        }
    }

    override suspend fun clearAfterAccountSwitch(
        expectedGeneration: Long,
        attempt: LoginAttempt
    ): Boolean = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (_, original, _) = load(applyLogout = false)
                val retry = logoutMarker.appliesSwitchTo(original) &&
                    original.loggedOut().generation == expectedGeneration
                if ((!retry && original.generation != expectedGeneration) ||
                    original.identity == null ||
                    original.refreshState.closesRegistration
                ) {
                    return@storageOperation false
                }
                val next = IdentitySnapshot(
                    generation = Math.addExact(original.generation, 1),
                    refreshState = RefreshState.LoggedOut,
                    closedSenderIds = original.closedSenderIds
                )
                attempt.commit {
                    logoutMarker.markLogout(next, accountSwitch = true)
                    check(persist(json.registrationDocument(next), null, LoginAttempt()))
                }
            }
        }
    }

    override suspend fun updateRenewal(
        expected: IdentitySnapshot,
        replacement: IdentitySnapshot,
        attempt: LoginAttempt
    ): Boolean = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (document, original, alias) = load()
                if (original.generation != expected.generation ||
                    original.identity?.senderContext() != expected.identity?.senderContext() ||
                    original.restoration != expected.restoration ||
                    original.renewal != expected.renewal ||
                    original.refreshState != expected.refreshState ||
                    original.closedSenderIds != expected.closedSenderIds
                ) {
                    return@storageOperation false
                }
                if (replacement.refreshState.closesRegistration || original.identity == null) {
                    validateRegistrationTransition(original, replacement)
                    return@storageOperation persist(
                        json.registrationDocument(replacement),
                        alias,
                        attempt,
                        registrationRevoked =
                            replacement.refreshState == RefreshState.RegistrationRevoked
                    )
                }
                check(!original.refreshState.closesRegistration)
                require(replacement.closedSenderIds == original.closedSenderIds)
                val identity = checkNotNull(replacement.identity)
                val originalIdentity = checkNotNull(original.identity)
                require(
                    identity.accountId == originalIdentity.accountId &&
                        identity.senderId == originalIdentity.senderId
                )
                val replacingBundle = identity !== expected.identity
                val nextGeneration = Math.addExact(
                    original.generation,
                    if (replacingBundle) 1L else 0L
                )
                require(replacement.generation == nextGeneration)
                identity.validate(Instant.now(), requireFresh = replacingBundle)
                if (replacingBundle) {
                    require(
                        original.renewal != null && replacement.renewal == null &&
                            replacement.refreshState == RefreshState.Active
                    )
                }
                replacement.renewal?.validate(identity, replacement.generation)
                val next = JsonObject(
                    document + mapOf(
                        "generation" to JsonPrimitive(replacement.generation),
                        "identity" to json.encodeToJsonElement(identity),
                        "renewal" to json.encodeToJsonElement(replacement.renewal),
                        "refreshState" to json.encodeToJsonElement(replacement.refreshState)
                    )
                )
                persist(next, alias, attempt)
            }
        }
    }

    override suspend fun accept(
        expectedGeneration: Long,
        identity: SenderIdentity,
        attempt: LoginAttempt
    ): Boolean = withContext(Dispatchers.IO) {
        writer.withLock {
            storageOperation {
                val (document, original, alias) = load()
                if (original.generation != expectedGeneration) return@storageOperation false
                check(!original.refreshState.closesRegistration)
                check(identity.senderId !in original.closedSenderIds)
                if (original.restoration != null && !original.retainsSender(identity)) {
                    return@storageOperation false
                }
                val previous = original.identity
                if (previous == null) {
                    check(
                        original.refreshState == RefreshState.Active ||
                            original.refreshState == RefreshState.LoggedOut
                    )
                } else {
                    require(
                        identity.accountId == previous.accountId &&
                            identity.senderId == previous.senderId
                    )
                }
                identity.validate(Instant.now(), requireFresh = true)
                val next = json.loginDocument(document, original, identity)
                if (original.refreshState ==
                    RefreshState.LoggedOut && !logoutMarker.appliesSwitchTo(original)
                ) {
                    logoutMarker.markLogout(original)
                }
                val accepted =
                    persist(next, alias.takeIf { original.retainsSender(identity) }, attempt)
                if (accepted && logoutMarker.exists()) logoutMarker.delete()
                accepted
            }
        }
    }

    private fun load(applyLogout: Boolean = true): Triple<JsonObject, IdentitySnapshot, String?> {
        if (!file.exists()) return Triple(JsonObject(emptyMap()), IdentitySnapshot(), null)
        val envelope = json.decodeFromString<ProtectedSnapshot>(file.readText(Charsets.UTF_8))
        val plaintext = protection.open(envelope, "identity")
        var document = try {
            json.decodeFromString<JsonObject>(plaintext.toString(Charsets.UTF_8))
        } finally {
            plaintext.fill(0)
        }
        val snapshot = json.snapshotAuthority(document)
        val version = document.getValue("version").jsonPrimitive.int
        if (version >= 2) json.validateSnapshotFields(document)
        if (version == IDENTITY_SNAPSHOT_VERSION) json.validateKeyReferences(document)
        if (version == 1) document = json.normalizeSnapshot(document)
        if (document.getValue("version").jsonPrimitive.int == 2) {
            document = json.protectPairingKeys(document, protection)
        }
        if (version != IDENTITY_SNAPSHOT_VERSION || envelope.version != 2) {
            check(persist(document, null, LoginAttempt()))
            return load(applyLogout)
        }
        if (logoutApplies(snapshot, applyLogout)) {
            val loggedOut = snapshot.loggedOut()
            if (logoutMarker.appliesSwitchTo(snapshot)) {
                val switched = loggedOut.copy(restoration = null)
                return Triple(json.registrationDocument(switched), switched, null)
            }
            return Triple(json.logoutDocument(document, loggedOut), loggedOut, envelope.keyAlias)
        }
        val identity = snapshot.identity
        if (snapshot.refreshState.closesRegistration && identity != null) {
            val closed = snapshot.copy(
                generation = Math.addExact(snapshot.generation, 1),
                identity = null,
                renewal = null,
                closedSenderIds = snapshot.closedSenderIds + identity.senderId
            )
            val migrated = json.registrationDocument(closed)
            check(persist(migrated, envelope.keyAlias, LoginAttempt()))
            return Triple(migrated, closed, envelope.keyAlias)
        }
        require(identity == null || identity.senderId !in snapshot.closedSenderIds)
        require(!snapshot.refreshState.closesRegistration || snapshot.closedSenderIds.isNotEmpty())
        return Triple(
            document,
            snapshot,
            envelope.keyAlias
        )
    }

    private fun validateRegistrationTransition(
        original: IdentitySnapshot,
        replacement: IdentitySnapshot
    ) {
        require(replacement.generation == Math.addExact(original.generation, 1))
        require(
            replacement.identity == null && replacement.renewal == null &&
                replacement.restoration == null
        )
        val senderId = original.identity?.senderId ?: original.restoration?.senderId
        if (senderId != null) {
            require(replacement.refreshState.closesRegistration)
            if (original.identity == null) {
                require(
                    original.refreshState == RefreshState.LoggedOut &&
                        replacement.refreshState == RefreshState.RegistrationRevoked
                )
            }
            require(
                replacement.closedSenderIds ==
                    original.closedSenderIds + senderId
            )
        } else {
            require(original.refreshState.closesRegistration)
            require(
                replacement.refreshState == RefreshState.Active ||
                    (
                        original.refreshState == RefreshState.RegistrationRevoked &&
                            replacement.refreshState == RefreshState.RegistrationClosed
                        )
            )
            require(replacement.closedSenderIds == original.closedSenderIds)
        }
    }

    private fun logoutApplies(snapshot: IdentitySnapshot, enabled: Boolean): Boolean =
        enabled && !snapshot.refreshState.closesRegistration && logoutMarker.appliesTo(snapshot)

    private fun persist(
        document: JsonObject,
        alias: String?,
        attempt: LoginAttempt,
        registrationRevoked: Boolean = false
    ): Boolean {
        val complete = json.protectPairingKeys(json.normalizeSnapshot(document), protection)
        json.validateSnapshotFields(complete)
        json.validateKeyReferences(complete)
        val plaintext = json.encodeToString(complete).toByteArray(Charsets.UTF_8)
        val protected = try {
            protection.seal(plaintext, alias, "identity")
        } finally {
            plaintext.fill(0)
        }
        return write(
            json.encodeToString(protected).toByteArray(Charsets.UTF_8),
            attempt,
            registrationRevoked
        )
    }

    private fun write(
        bytes: ByteArray,
        attempt: LoginAttempt,
        registrationRevoked: Boolean
    ): Boolean {
        val pending = File(file.parentFile, "identity.snapshot.new")
        try {
            FileOutputStream(pending).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            return attempt.commit(registrationRevoked) {
                Files.move(
                    pending.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            Files.deleteIfExists(pending.toPath())
        }
    }

    private inline fun <Result> storageOperation(action: () -> Result): Result = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw IdentityStorageException()
    }

    private companion object {
        val writers = ConcurrentHashMap<String, Mutex>()
    }
}
