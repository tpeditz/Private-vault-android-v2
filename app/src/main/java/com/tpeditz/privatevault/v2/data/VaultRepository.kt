package com.tpeditz.privatevault.v2.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.tpeditz.privatevault.v2.security.BiometricKeystoreManager
import com.tpeditz.privatevault.v2.security.CryptoEngine
import com.tpeditz.privatevault.v2.security.PasswordPolicy
import com.tpeditz.privatevault.v2.security.SafeVaultLogger
import com.tpeditz.privatevault.v2.security.StreamingMediaCryptoEngine
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.Reader
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.CancellationException
import org.bouncycastle.util.encoders.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher

sealed interface AuthResult {
    data class Success(val slotId: Int, val isDecoyPolicyActive: Boolean) : AuthResult
    data object IncorrectPassword : AuthResult
    data object InvalidPassword : AuthResult
    data class LockedOut(val remainingSeconds: Int) : AuthResult
    data class Error(val message: String) : AuthResult
}

private fun safeGetDatabase(context: Context): PrivateVaultDatabase? = try {
    PrivateVaultDatabase.getInstance(context)
} catch (_: Throwable) {
    null
}

class VaultRepository(
    private val context: Context?,
    private val database: PrivateVaultDatabase?,
    private val dao: VaultDao,
    private val sessionManager: VaultSessionManager,
    private val preferencesRepository: AppPreferencesRepository? = null,
    private val baseFilesDir: File? = null,
    private val baseCacheDir: File? = null,
    private val lockoutStore: UnlockLockoutStore? = preferencesRepository,
    private val elapsedClock: () -> Long = {
        try {
            android.os.SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }
    },
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    val filesDir: File get() = baseFilesDir ?: context?.filesDir ?: throw IllegalStateException("filesDir not configured")
    val cacheDir: File get() = baseCacheDir ?: context?.cacheDir ?: throw IllegalStateException("cacheDir not configured")

    constructor(
        context: Context,
        database: PrivateVaultDatabase,
        sessionManager: VaultSessionManager,
        preferencesRepository: AppPreferencesRepository? = null
    ) : this(
        context = context,
        database = database,
        dao = database.vaultDao(),
        sessionManager = sessionManager,
        preferencesRepository = preferencesRepository,
        baseFilesDir = null,
        baseCacheDir = null
    )

    constructor(
        context: Context,
        dao: VaultDao,
        sessionManager: VaultSessionManager,
        preferencesRepository: AppPreferencesRepository? = null
    ) : this(
        context = context,
        database = safeGetDatabase(context),
        dao = dao,
        sessionManager = sessionManager,
        preferencesRepository = preferencesRepository,
        baseFilesDir = null,
        baseCacheDir = null
    )

    constructor(
        dao: VaultDao,
        sessionManager: VaultSessionManager,
        filesDir: File,
        cacheDir: File
    ) : this(
        context = null,
        database = null,
        dao = dao,
        sessionManager = sessionManager,
        preferencesRepository = null,
        baseFilesDir = filesDir,
        baseCacheDir = cacheDir
    )

    companion object {
        const val RECOVERY_JOURNAL_DIR_NAME = "restore_recovery_journal"
        const val RECOVERY_MANIFEST_FILE_NAME = "restore_manifest.json"
        const val STATE_PREPARING = "PREPARING"
        const val STATE_STAGED = "STAGED"
        const val STATE_COPIED = "COPIED"
        const val STATE_COMMITTED = "COMMITTED"
    }

    interface TransactionalVaultDao {
        suspend fun <T> withTransaction(block: suspend () -> T): T
    }

    private val kdfMutex = Mutex()
    private val vaultMutationMutex = Mutex()
    private val lockoutMutex = Mutex()

    init {
        runCatching { recoverIncompleteRestoreIfPresent() }
    }

    @Volatile
    private var lockoutStateLoaded = false

    @Volatile
    private var failedAttemptCount = 0

    @Volatile
    private var lockoutDurationMs = 0L

    @Volatile
    private var lockoutStartedElapsedMs = 0L

    @Volatile
    private var lockoutStartedWallMs = 0L

    @Volatile
    private var lockoutUntilMonotonicMs = 0L

    @Volatile
    private var lockoutUntilWallMs = 0L

    private fun applyLockoutSnapshotLocked(snap: UnlockLockoutSnapshot) {
        failedAttemptCount = snap.failedAttemptCount.coerceAtLeast(0)
        lockoutDurationMs = snap.lockoutDurationMs.coerceIn(0L, AppPreferencesRepository.MAX_UNLOCK_LOCKOUT_MS)
        lockoutStartedElapsedMs = snap.lockoutStartedElapsedMs.coerceAtLeast(0L)
        lockoutStartedWallMs = snap.lockoutStartedWallMs.coerceAtLeast(0L)
        lockoutUntilMonotonicMs = snap.lockoutUntilElapsedMs.coerceAtLeast(0L)
        lockoutUntilWallMs = snap.lockoutUntilWallMs.coerceAtLeast(0L)
    }

    private suspend fun ensureLockoutLoaded() {
        if (lockoutStateLoaded) return
        lockoutMutex.withLock {
            if (!lockoutStateLoaded) {
                val store = lockoutStore
                if (store != null) {
                    runCatching { store.readLockoutSnapshot() }
                        .getOrNull()
                        ?.let(::applyLockoutSnapshotLocked)
                }
                lockoutStateLoaded = true
            }
        }
    }

    private fun computeBoundedRemainingLockoutMs(nowElapsedMs: Long, nowWallMs: Long): Long {
        val duration = lockoutDurationMs.coerceIn(0L, AppPreferencesRepository.MAX_UNLOCK_LOCKOUT_MS)
        if (duration <= 0L) return 0L

        val sameBoot = lockoutStartedElapsedMs > 0L &&
            nowElapsedMs >= lockoutStartedElapsedMs &&
            lockoutUntilMonotonicMs >= lockoutStartedElapsedMs
        if (sameBoot) {
            return (lockoutUntilMonotonicMs - nowElapsedMs).coerceIn(0L, duration)
        }

        // Reboot occurred (monotonic clock reset) or missing elapsed anchor: reconcile via wall clock.
        if (lockoutStartedWallMs > 0L && nowWallMs >= lockoutStartedWallMs) {
            val elapsedWall = (nowWallMs - lockoutStartedWallMs).coerceAtLeast(0L)
            return (duration - elapsedWall).coerceIn(0L, duration)
        }

        // Wall clock moved backward across reboot: rebase monotonic window cleanly so lockout stays bounded <= 60s.
        lockoutStartedElapsedMs = nowElapsedMs
        lockoutStartedWallMs = nowWallMs
        lockoutUntilMonotonicMs = nowElapsedMs + duration
        lockoutUntilWallMs = nowWallMs + duration
        return duration
    }

    private suspend fun recordFailedUnlockAttempt(): Int {
        ensureLockoutLoaded()
        return lockoutMutex.withLock {
            failedAttemptCount++
            val newDuration = when {
                failedAttemptCount >= 10 -> AppPreferencesRepository.MAX_UNLOCK_LOCKOUT_MS
                failedAttemptCount >= 5 -> 30_000L
                else -> 0L
            }
            val nowElapsed = elapsedClock()
            val nowWall = wallClock()
            if (newDuration > 0L) {
                lockoutDurationMs = newDuration
                lockoutStartedElapsedMs = nowElapsed
                lockoutStartedWallMs = nowWall
                lockoutUntilMonotonicMs = nowElapsed + newDuration
                lockoutUntilWallMs = nowWall + newDuration
            } else {
                lockoutDurationMs = 0L
                lockoutStartedElapsedMs = 0L
                lockoutStartedWallMs = 0L
                lockoutUntilMonotonicMs = 0L
                lockoutUntilWallMs = 0L
            }
            lockoutStateLoaded = true
            val snapshot = UnlockLockoutSnapshot(
                failedAttemptCount = failedAttemptCount,
                lockoutDurationMs = lockoutDurationMs,
                lockoutStartedElapsedMs = lockoutStartedElapsedMs,
                lockoutStartedWallMs = lockoutStartedWallMs,
                lockoutUntilElapsedMs = lockoutUntilMonotonicMs,
                lockoutUntilWallMs = lockoutUntilWallMs
            )
            lockoutStore?.let { store -> runCatching { store.writeLockoutSnapshot(snapshot) } }
            val remMs = computeBoundedRemainingLockoutMs(nowElapsed, nowWall)
            if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
        }
    }

    private suspend fun resetLockoutState() {
        lockoutMutex.withLock {
            failedAttemptCount = 0
            lockoutDurationMs = 0L
            lockoutStartedElapsedMs = 0L
            lockoutStartedWallMs = 0L
            lockoutUntilMonotonicMs = 0L
            lockoutUntilWallMs = 0L
            lockoutStateLoaded = true
            lockoutStore?.let { store -> runCatching { store.clearLockoutSnapshot() } }
        }
    }

    fun getLockoutRemainingSeconds(): Int {
        if (!lockoutStateLoaded && lockoutStore != null) {
            runCatching { runBlocking { ensureLockoutLoaded() } }
        }
        val remainingMs = computeBoundedRemainingLockoutMs(elapsedClock(), wallClock())
        return if (remainingMs > 0L) ((remainingMs + 999L) / 1000L).toInt() else 0
    }

    suspend fun isVaultInitialized(): Boolean = withContext(Dispatchers.IO) {
        dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) != null
    }

    suspend fun isDecoyConfigured(): Boolean = withContext(Dispatchers.IO) {
        val session = sessionManager.getActiveSession()
        session?.slotId == VaultSessionManager.REAL_SLOT && session.isDecoyConfiguredInRealVault
    }

    /**
     * Initializes a brand-new vault with Slot 0 (Real) and Slot 1 (dummy sealed Decoy).
     */
    suspend fun createInitialVault(
        masterPasswordChars: CharArray,
        kdfParams: CryptoEngine.KdfParams = CryptoEngine.KdfParams()
    ): AuthResult = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                if (dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) != null ||
                    dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT) != null) {
                    return@withContext AuthResult.Error("A vault already exists. Unlock the existing vault instead.")
                }
                val policy = PasswordPolicy.validateNewPassword(masterPasswordChars, "Master password")
                if (!policy.isValid) {
                    return@withContext AuthResult.Error(policy.errorMessage ?: "Invalid master password.")
                }
                kdfParams.validateBounds()

            val now = System.currentTimeMillis()
            val realSalt = CryptoEngine.generateSalt()
            val realNonce = CryptoEngine.generateNonce()
            val realDek = CryptoEngine.generateDek()

            var realKek: ByteArray? = null
            try {
                realKek = CryptoEngine.deriveKeyArgon2id(
                    passwordChars = masterPasswordChars,
                    salt = realSalt,
                    params = kdfParams,
                    normalizeUnicodeNfc = true
                )

                val realPayload = CryptoEngine.UnwrappedEnvelopePayload(
                    slotRoleFlag = CryptoEngine.SLOT_ROLE_ACTIVE,
                    decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                    createdAtEpochMs = now,
                    rotatedAtEpochMs = now,
                    dekBytes = realDek
                )

                val wrappedReal = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = realKek,
                    nonce = realNonce,
                    slotId = VaultSessionManager.REAL_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    params = kdfParams,
                    payload = realPayload
                )

                val realEnvelope = VaultEnvelopeEntity(
                    slotId = VaultSessionManager.REAL_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    kdfAlgorithm = kdfParams.algorithm,
                    kdfSalt = realSalt,
                    kdfMemoryKb = kdfParams.memoryKb,
                    kdfIterations = kdfParams.iterations,
                    kdfParallelism = kdfParams.parallelism,
                    envelopeNonce = realNonce,
                    wrappedPayloadCiphertext = wrappedReal
                )

                // Slot 1 (Decoy) dummy envelope: random unrecoverable KEK
                val decoySalt = CryptoEngine.generateSalt()
                val decoyNonce = CryptoEngine.generateNonce()
                val dummyDek = CryptoEngine.generateDek()
                val dummyKek = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)

                val dummyPayload = CryptoEngine.UnwrappedEnvelopePayload(
                    slotRoleFlag = CryptoEngine.SLOT_ROLE_DUMMY,
                    decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                    createdAtEpochMs = now,
                    rotatedAtEpochMs = now,
                    dekBytes = dummyDek
                )

                val wrappedDecoy = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = dummyKek,
                    nonce = decoyNonce,
                    slotId = VaultSessionManager.DECOY_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    params = kdfParams,
                    payload = dummyPayload
                )

                val decoyEnvelope = VaultEnvelopeEntity(
                    slotId = VaultSessionManager.DECOY_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    kdfAlgorithm = kdfParams.algorithm,
                    kdfSalt = decoySalt,
                    kdfMemoryKb = kdfParams.memoryKb,
                    kdfIterations = kdfParams.iterations,
                    kdfParallelism = kdfParams.parallelism,
                    envelopeNonce = decoyNonce,
                    wrappedPayloadCiphertext = wrappedDecoy
                )

                // Provision default folders for Slot 0
                val defaultFolders = listOf(
                    VaultFolder(
                        id = VaultFolder.DEFAULT_NOTE_FOLDER_ID,
                        name = VaultFolder.DEFAULT_FOLDER_NAME,
                        scope = FolderScope.NOTES,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now
                    ),
                    VaultFolder(
                        id = VaultFolder.DEFAULT_CREDENTIAL_FOLDER_ID,
                        name = VaultFolder.DEFAULT_FOLDER_NAME,
                        scope = FolderScope.CREDENTIALS,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now
                    ),
                    VaultFolder(
                        id = VaultFolder.DEFAULT_DOCUMENT_FOLDER_ID,
                        name = VaultFolder.DEFAULT_FOLDER_NAME,
                        scope = FolderScope.DOCUMENTS,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now
                    )
                )

                val initialEncryptedRecords = defaultFolders.map { folder ->
                    val encoded = VaultRecordCodec.encode(folder)
                    val nonce = CryptoEngine.generateNonce()
                    val aad = CryptoEngine.buildRecordAad(VaultSessionManager.REAL_SLOT, folder.id)
                    val cipher = CryptoEngine.encryptAesGcm(realDek, nonce, encoded, aad)
                    EncryptedRecordEntity(
                        recordId = folder.id,
                        vaultSlot = VaultSessionManager.REAL_SLOT,
                        schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                        nonce = nonce,
                        ciphertext = cipher
                    )
                }

                dao.initializeVaultAtomically(
                    envelopes = listOf(realEnvelope, decoyEnvelope),
                    initialRecords = initialEncryptedRecords
                )

                sessionManager.openSession(
                    slotId = VaultSessionManager.REAL_SLOT,
                    dekBytes = realDek,
                    isDecoyConfiguredInRealVault = false
                )

                AuthResult.Success(VaultSessionManager.REAL_SLOT, false)
            } finally {
                realKek?.let { Arrays.fill(it, 0.toByte()) }
                Arrays.fill(realDek, 0.toByte())
            }
            }
        }
    }

    /**
     * Atomically initializes a fresh vault and commits a validated staged backup in one coherent
     * operation (R4). Staged assets are validated and durable copies are synced before the single
     * Room transaction initializes envelopes, default folders, and restored records; if anything
     * fails or cancels before commit, uncommitted durable files are rolled back while the database
     * remains uninitialized and the staged backup stays ready for safe retry.
     */
    suspend fun initializeVaultAndCommitRestore(
        masterPasswordChars: CharArray,
        staged: StagedBackupRestore,
        mode: RestoreMode = if (staged.payload.isVerifiedFullBackup) RestoreMode.REPLACE_ACTIVE_VAULT else RestoreMode.MERGE_KEEP_NEWEST,
        allowUnknownScopeReplace: Boolean = true,
        kdfParams: CryptoEngine.KdfParams = CryptoEngine.KdfParams(),
        isCancelled: () -> Boolean = { false }
    ): AuthResult = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                if (isCancelled()) throw CancellationException("First-launch restore cancelled before initialization.")
                if (dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) != null ||
                    dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT) != null
                ) {
                    return@withLock AuthResult.Error("A vault already exists. Unlock the existing vault to restore.")
                }
                val policy = PasswordPolicy.validateNewPassword(masterPasswordChars, "Master password")
                if (!policy.isValid) {
                    return@withLock AuthResult.Error(policy.errorMessage ?: "Invalid master password.")
                }
                kdfParams.validateBounds()
                enforceRestoreModeScopePolicy(staged.payload, mode, allowUnknownScopeReplace)

                val assetPlan = validateAndPlanStagedAssetsForSlot(staged, VaultSessionManager.REAL_SLOT, isCancelled)
                if (isCancelled()) throw CancellationException("First-launch restore cancelled during asset validation.")

                val now = System.currentTimeMillis()
                val realSalt = CryptoEngine.generateSalt()
                val realNonce = CryptoEngine.generateNonce()
                val realDek = CryptoEngine.generateDek()
                var realKek: ByteArray? = null

                val recoveryJournalDir = File(filesDir, RECOVERY_JOURNAL_DIR_NAME)
                val journalFile = File(recoveryJournalDir, RECOVERY_MANIFEST_FILE_NAME)
                if (journalFile.exists()) {
                    check(executeRecoveryRollback(recoveryJournalDir, journalFile)) { "Previous restore recovery is still pending." }
                }

                var journalWritten = false
                try {
                    realKek = CryptoEngine.deriveKeyArgon2id(
                        passwordChars = masterPasswordChars,
                        salt = realSalt,
                        params = kdfParams,
                        normalizeUnicodeNfc = true
                    )
                    if (isCancelled()) throw CancellationException("First-launch restore cancelled during key derivation.")

                    val realPayload = CryptoEngine.UnwrappedEnvelopePayload(
                        slotRoleFlag = CryptoEngine.SLOT_ROLE_ACTIVE,
                        decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                        createdAtEpochMs = now,
                        rotatedAtEpochMs = now,
                        dekBytes = realDek
                    )
                    val wrappedReal = CryptoEngine.wrapEnvelopePayload(
                        kekBytes = realKek,
                        nonce = realNonce,
                        slotId = VaultSessionManager.REAL_SLOT,
                        envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                        params = kdfParams,
                        payload = realPayload
                    )
                    val realEnvelope = VaultEnvelopeEntity(
                        slotId = VaultSessionManager.REAL_SLOT,
                        envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                        kdfAlgorithm = kdfParams.algorithm,
                        kdfSalt = realSalt,
                        kdfMemoryKb = kdfParams.memoryKb,
                        kdfIterations = kdfParams.iterations,
                        kdfParallelism = kdfParams.parallelism,
                        envelopeNonce = realNonce,
                        wrappedPayloadCiphertext = wrappedReal
                    )

                    val decoySalt = CryptoEngine.generateSalt()
                    val decoyNonce = CryptoEngine.generateNonce()
                    val dummyDek = CryptoEngine.generateDek()
                    val dummyKek = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)
                    val dummyPayload = CryptoEngine.UnwrappedEnvelopePayload(
                        slotRoleFlag = CryptoEngine.SLOT_ROLE_DUMMY,
                        decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                        createdAtEpochMs = now,
                        rotatedAtEpochMs = now,
                        dekBytes = dummyDek
                    )
                    val wrappedDecoy = CryptoEngine.wrapEnvelopePayload(
                        kekBytes = dummyKek,
                        nonce = decoyNonce,
                        slotId = VaultSessionManager.DECOY_SLOT,
                        envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                        params = kdfParams,
                        payload = dummyPayload
                    )
                    Arrays.fill(dummyDek, 0.toByte())
                    Arrays.fill(dummyKek, 0.toByte())
                    val decoyEnvelope = VaultEnvelopeEntity(
                        slotId = VaultSessionManager.DECOY_SLOT,
                        envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                        kdfAlgorithm = kdfParams.algorithm,
                        kdfSalt = decoySalt,
                        kdfMemoryKb = kdfParams.memoryKb,
                        kdfIterations = kdfParams.iterations,
                        kdfParallelism = kdfParams.parallelism,
                        envelopeNonce = decoyNonce,
                        wrappedPayloadCiphertext = wrappedDecoy
                    )

                    val restoredIds = staged.payload.items.mapTo(HashSet(staged.payload.items.size)) { it.id }
                    val defaultFolders = listOf(
                        VaultFolder(
                            id = VaultFolder.DEFAULT_NOTE_FOLDER_ID,
                            name = VaultFolder.DEFAULT_FOLDER_NAME,
                            scope = FolderScope.NOTES,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now
                        ),
                        VaultFolder(
                            id = VaultFolder.DEFAULT_CREDENTIAL_FOLDER_ID,
                            name = VaultFolder.DEFAULT_FOLDER_NAME,
                            scope = FolderScope.CREDENTIALS,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now
                        ),
                        VaultFolder(
                            id = VaultFolder.DEFAULT_DOCUMENT_FOLDER_ID,
                            name = VaultFolder.DEFAULT_FOLDER_NAME,
                            scope = FolderScope.DOCUMENTS,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now
                        )
                    ).filterNot { restoredIds.contains(it.id) }

                    val initialSeedRecords = defaultFolders.map { folder ->
                        val encoded = VaultRecordCodec.encode(folder)
                        val nonce = CryptoEngine.generateNonce()
                        val aad = CryptoEngine.buildRecordAad(VaultSessionManager.REAL_SLOT, folder.id)
                        val cipher = CryptoEngine.encryptAesGcm(realDek, nonce, encoded, aad)
                        EncryptedRecordEntity(
                            recordId = folder.id,
                            vaultSlot = VaultSessionManager.REAL_SLOT,
                            schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                            nonce = nonce,
                            ciphertext = cipher
                        )
                    }

                    val mediaDir = File(filesDir, "media").apply { mkdirs() }
                    val thumbDir = File(filesDir, "thumbs").apply { mkdirs() }
                    val docDir = File(filesDir, "documents").apply { mkdirs() }
                    val stagedMediaDir = File(staged.stagingDir, "media")
                    val stagedThumbDir = File(staged.stagingDir, "thumbs")
                    val stagedDocDir = resolveStagedDocDir(staged.stagingDir)

                    val commitToken = UUID.randomUUID().toString().replace("-", "").take(12)
                    val writtenDurableFiles = collectPlannedDurableFiles(
                        itemsToRestore = staged.payload.items,
                        commitToken = commitToken,
                        mediaDir = mediaDir,
                        thumbDir = thumbDir,
                        docDir = docDir
                    )

                    writeRecoveryJournal(
                        recoveryJournalDir = recoveryJournalDir,
                        journalFile = journalFile,
                        slotId = VaultSessionManager.REAL_SLOT,
                        mode = mode,
                        state = STATE_PREPARING,
                        stagingDir = staged.stagingDir,
                        writtenAssetFiles = writtenDurableFiles,
                        filesToDeleteAfterCommit = emptyList()
                    )
                    journalWritten = true

                    val durableMediaRelPaths = mutableMapOf<String, Pair<String, String>>()
                    val durableDocRelPaths = mutableMapOf<String, String>()
                    val preparedRestoreItems = copyDurableRestoreAssets(
                        itemsToRestore = staged.payload.items,
                        destSlotId = VaultSessionManager.REAL_SLOT,
                        sourceSlotsByAssetId = assetPlan.sourceSlotsByAssetId,
                        commitToken = commitToken,
                        mediaDir = mediaDir,
                        thumbDir = thumbDir,
                        docDir = docDir,
                        stagedMediaDir = stagedMediaDir,
                        stagedThumbDir = stagedThumbDir,
                        stagedDocDir = stagedDocDir,
                        durableMediaRelPaths = durableMediaRelPaths,
                        durableDocRelPaths = durableDocRelPaths,
                        isCancelled = isCancelled
                    )

                    writeRecoveryJournal(
                        recoveryJournalDir = recoveryJournalDir,
                        journalFile = journalFile,
                        slotId = VaultSessionManager.REAL_SLOT,
                        mode = mode,
                        state = STATE_STAGED,
                        stagingDir = staged.stagingDir,
                        writtenAssetFiles = writtenDurableFiles,
                        filesToDeleteAfterCommit = emptyList()
                    )

                    if (isCancelled()) throw CancellationException("First-launch restore cancelled before vault commit.")

                    var dbCommitted = false
                    try {
                        runInTransaction {
                            check(
                                dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) == null &&
                                    dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT) == null
                            ) { "A vault was initialized concurrently. Unlock it instead." }
                            dao.initializeVaultAtomically(
                                envelopes = listOf(realEnvelope, decoyEnvelope),
                                initialRecords = initialSeedRecords
                            )
                            persistRestoredItemsInTransaction(
                                slotId = VaultSessionManager.REAL_SLOT,
                                dek = realDek,
                                itemsToRestore = preparedRestoreItems,
                                durableMediaRelPaths = durableMediaRelPaths,
                                durableDocRelPaths = durableDocRelPaths
                            )
                        }
                        dbCommitted = true
                    } catch (e: Exception) {
                        if (!dbCommitted && journalWritten && journalFile.exists()) {
                            executeRecoveryRollback(recoveryJournalDir, journalFile)
                        }
                        throw e
                    }

                    runCatching {
                        writeRecoveryJournal(
                            recoveryJournalDir = recoveryJournalDir,
                            journalFile = journalFile,
                            slotId = VaultSessionManager.REAL_SLOT,
                            mode = mode,
                            state = STATE_COMMITTED,
                            stagingDir = staged.stagingDir,
                            writtenAssetFiles = writtenDurableFiles,
                            filesToDeleteAfterCommit = emptyList()
                        )
                        recoveryJournalDir.deleteRecursively()
                    }
                    runCatching { staged.stagingDir.deleteRecursively() }

                    sessionManager.openSession(
                        slotId = VaultSessionManager.REAL_SLOT,
                        dekBytes = realDek,
                        isDecoyConfiguredInRealVault = false
                    )
                    AuthResult.Success(VaultSessionManager.REAL_SLOT, false)
                } catch (e: Exception) {
                    if (journalWritten && journalFile.exists()) {
                        runCatching { executeRecoveryRollback(recoveryJournalDir, journalFile) }
                    }
                    throw e
                } finally {
                    realKek?.let { Arrays.fill(it, 0.toByte()) }
                    Arrays.fill(realDek, 0.toByte())
                }
            }
        }
    }

    /**
     * Unlocks the vault using the supplied password. Checks Slot 0 first, then Slot 1.
     */
    suspend fun unlockVault(
        passwordChars: CharArray,
        authGeneration: Long = sessionManager.currentAuthRequestGeneration()
    ): AuthResult = withContext(Dispatchers.IO) {
        kdfMutex.withLock {
            if (!sessionManager.isAuthRequestCurrent(authGeneration)) {
                return@withLock AuthResult.Error("Unlock interrupted by lock event.")
            }
            ensureLockoutLoaded()
            val remainingLockout = getLockoutRemainingSeconds()
            if (remainingLockout > 0) {
                return@withLock AuthResult.LockedOut(remainingLockout)
            }

            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT)
                ?: return@withLock AuthResult.Error("Vault is not initialized.")
            val decoyEnv = dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT)

            val realParams = CryptoEngine.KdfParams(
                algorithm = realEnv.kdfAlgorithm,
                memoryKb = realEnv.kdfMemoryKb,
                iterations = realEnv.kdfIterations,
                parallelism = realEnv.kdfParallelism
            )

            var realPayload: CryptoEngine.UnwrappedEnvelopePayload? = null
            var decoyPayload: CryptoEngine.UnwrappedEnvelopePayload? = null
            try {
                // 1. Evaluate Slot 0 (Real Vault)
                var realKek: ByteArray? = null
                try {
                    realKek = CryptoEngine.deriveKeyArgon2id(
                        passwordChars = passwordChars,
                        salt = realEnv.kdfSalt,
                        params = realParams,
                        normalizeUnicodeNfc = true
                    )
                    realPayload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                        kekBytes = realKek,
                        nonce = realEnv.envelopeNonce,
                        slotId = VaultSessionManager.REAL_SLOT,
                        envelopeVersion = realEnv.envelopeVersion,
                        params = realParams,
                        wrappedCiphertext = realEnv.wrappedPayloadCiphertext
                    )

                    if (realPayload == null && CryptoEngine.hasDistinctLegacyNonNfcForm(passwordChars)) {
                        Arrays.fill(realKek, 0.toByte())
                        realKek = CryptoEngine.deriveKeyArgon2id(
                            passwordChars = passwordChars,
                            salt = realEnv.kdfSalt,
                            params = realParams,
                            normalizeUnicodeNfc = false
                        )
                        realPayload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                            kekBytes = realKek,
                            nonce = realEnv.envelopeNonce,
                            slotId = VaultSessionManager.REAL_SLOT,
                            envelopeVersion = realEnv.envelopeVersion,
                            params = realParams,
                            wrappedCiphertext = realEnv.wrappedPayloadCiphertext
                        )
                    }
                } finally {
                    realKek?.let { Arrays.fill(it, 0.toByte()) }
                }

                // 2. Always evaluate Slot 1 (Decoy / sealed dummy slot) for real-vs-decoy unlock latency parity.
                if (decoyEnv != null) {
                    val decoyParams = CryptoEngine.KdfParams(
                        algorithm = decoyEnv.kdfAlgorithm,
                        memoryKb = decoyEnv.kdfMemoryKb,
                        iterations = decoyEnv.kdfIterations,
                        parallelism = decoyEnv.kdfParallelism
                    )
                    var decoyKek: ByteArray? = null
                    try {
                        decoyKek = CryptoEngine.deriveKeyArgon2id(
                            passwordChars = passwordChars,
                            salt = decoyEnv.kdfSalt,
                            params = decoyParams,
                            normalizeUnicodeNfc = true
                        )
                        decoyPayload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                            kekBytes = decoyKek,
                            nonce = decoyEnv.envelopeNonce,
                            slotId = VaultSessionManager.DECOY_SLOT,
                            envelopeVersion = decoyEnv.envelopeVersion,
                            params = decoyParams,
                            wrappedCiphertext = decoyEnv.wrappedPayloadCiphertext
                        )

                        if (decoyPayload == null && CryptoEngine.hasDistinctLegacyNonNfcForm(passwordChars)) {
                            Arrays.fill(decoyKek, 0.toByte())
                            decoyKek = CryptoEngine.deriveKeyArgon2id(
                                passwordChars = passwordChars,
                                salt = decoyEnv.kdfSalt,
                                params = decoyParams,
                                normalizeUnicodeNfc = false
                            )
                            decoyPayload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                                kekBytes = decoyKek,
                                nonce = decoyEnv.envelopeNonce,
                                slotId = VaultSessionManager.DECOY_SLOT,
                                envelopeVersion = decoyEnv.envelopeVersion,
                                params = decoyParams,
                                wrappedCiphertext = decoyEnv.wrappedPayloadCiphertext
                            )
                        }
                    } finally {
                        decoyKek?.let { Arrays.fill(it, 0.toByte()) }
                    }
                }

                if (!sessionManager.isAuthRequestCurrent(authGeneration)) {
                    return@withLock AuthResult.Error("Unlock interrupted by lock event.")
                }
                val matchedReal = realPayload?.takeIf { it.isActiveVault }
                if (matchedReal != null) {
                    val session = sessionManager.openSessionIfGenerationMatches(
                        expectedAuthGeneration = authGeneration,
                        slotId = VaultSessionManager.REAL_SLOT,
                        dekBytes = matchedReal.dekBytes,
                        isDecoyConfiguredInRealVault = matchedReal.isDecoyPolicyEnabled
                    )
                    return@withLock if (session != null) {
                        resetLockoutState()
                        AuthResult.Success(VaultSessionManager.REAL_SLOT, matchedReal.isDecoyPolicyEnabled)
                    } else {
                        AuthResult.Error("Unlock interrupted by lock event.")
                    }
                }

                val matchedDecoy = decoyPayload?.takeIf { it.isActiveVault }
                if (matchedDecoy != null) {
                    val session = sessionManager.openSessionIfGenerationMatches(
                        expectedAuthGeneration = authGeneration,
                        slotId = VaultSessionManager.DECOY_SLOT,
                        dekBytes = matchedDecoy.dekBytes,
                        isDecoyConfiguredInRealVault = false
                    )
                    return@withLock if (session != null) {
                        resetLockoutState()
                        AuthResult.Success(VaultSessionManager.DECOY_SLOT, false)
                    } else {
                        AuthResult.Error("Unlock interrupted by lock event.")
                    }
                }
            } finally {
                realPayload?.wipe()
                decoyPayload?.wipe()
            }

            val lockoutRem = recordFailedUnlockAttempt()
            if (lockoutRem > 0) {
                AuthResult.LockedOut(lockoutRem)
            } else {
                AuthResult.IncorrectPassword
            }
        }
    }

    suspend fun getBiometricIvForUnlock(): ByteArray? = withContext(Dispatchers.IO) {
        val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT)
        realEnv?.biometricNonce
    }

    suspend fun getBiometricNonceSha256Hex(): String? = withContext(Dispatchers.IO) {
        val nonce = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT)?.biometricNonce ?: return@withContext null
        BiometricKeystoreManager.nonceSha256Hex(nonce)
    }

    /**
     * Unlocks Slot 0 using Android Keystore wrapped biometric key.
     */
    suspend fun unlockWithBiometric(
        cipher: Cipher,
        authGeneration: Long = sessionManager.currentAuthRequestGeneration()
    ): AuthResult = withContext(Dispatchers.IO) {
        if (!sessionManager.isAuthRequestCurrent(authGeneration)) {
            return@withContext AuthResult.Error("Unlock interrupted by lock event.")
        }
        ensureLockoutLoaded()
        val remainingLockout = getLockoutRemainingSeconds()
        if (remainingLockout > 0) {
            return@withContext AuthResult.LockedOut(remainingLockout)
        }

        val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT)
            ?: return@withContext AuthResult.Error("Vault not initialized.")
        val bioWrapped = realEnv.biometricWrappedDek
            ?: return@withContext AuthResult.Error("Biometric unlock not enrolled.")

        var dekBytes: ByteArray? = null
        try {
            dekBytes = BiometricKeystoreManager.unwrapDekWithCipher(cipher, bioWrapped)
            val session = sessionManager.openSessionIfGenerationMatches(
                expectedAuthGeneration = authGeneration,
                slotId = VaultSessionManager.REAL_SLOT,
                dekBytes = dekBytes,
                isDecoyConfiguredInRealVault = false
            )
            if (session != null) {
                resetLockoutState()
                AuthResult.Success(VaultSessionManager.REAL_SLOT, false)
            } else {
                AuthResult.Error("Unlock interrupted by lock event.")
            }
        } catch (_: Exception) {
            AuthResult.Error("Biometric decryption failed.")
        } finally {
            dekBytes?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    /**
     * Enrolls biometrics for Slot 0, invoking [beforeDbWrite] with the SHA-256 hex digest of the
     * newly generated GCM IV strictly before committing the wrapped DEK to SQLite.
     */
    suspend fun enrollBiometricKey(
        cipher: Cipher,
        beforeDbWrite: suspend (nonceSha256Hex: String) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val session = sessionManager.requireUnlockedSession()
            require(session.slotId == VaultSessionManager.REAL_SLOT && !session.isDecoyConfiguredInRealVault) {
                "Biometrics are unavailable for this vault configuration."
            }

            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) ?: return@withLock false
            val dek = session.borrowDekCopy()
            try {
                val wrapped = BiometricKeystoreManager.wrapDekWithCipher(cipher, dek)
                val nonceSha256 = BiometricKeystoreManager.nonceSha256Hex(wrapped.iv)
                beforeDbWrite(nonceSha256)
                val updated = realEnv.copy(
                    biometricNonce = wrapped.iv,
                    biometricWrappedDek = wrapped.ciphertext
                )
                dao.upsertEnvelope(updated)
                true
            } finally {
                Arrays.fill(dek, 0.toByte())
            }
        }
    }

    suspend fun disableBiometricKey(): Unit = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT)
            if (realEnv != null) {
                val updated = realEnv.copy(
                    biometricNonce = null,
                    biometricWrappedDek = null
                )
                dao.upsertEnvelope(updated)
            }
            BiometricKeystoreManager.deleteBiometricKey()
        }
    }

    private fun unwrapEnvelopeWithKekAndLegacyFallback(
        passwordChars: CharArray,
        envelope: VaultEnvelopeEntity
    ): Pair<CryptoEngine.UnwrappedEnvelopePayload, ByteArray>? {
        val params = CryptoEngine.KdfParams(
            algorithm = envelope.kdfAlgorithm,
            memoryKb = envelope.kdfMemoryKb,
            iterations = envelope.kdfIterations,
            parallelism = envelope.kdfParallelism
        )
        var kek: ByteArray? = null
        var succeeded = false
        return try {
            kek = CryptoEngine.deriveKeyArgon2id(
                passwordChars = passwordChars,
                salt = envelope.kdfSalt,
                params = params,
                normalizeUnicodeNfc = true
            )
            var payload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                kekBytes = kek,
                nonce = envelope.envelopeNonce,
                slotId = envelope.slotId,
                envelopeVersion = envelope.envelopeVersion,
                params = params,
                wrappedCiphertext = envelope.wrappedPayloadCiphertext
            )
            if (payload == null && CryptoEngine.hasDistinctLegacyNonNfcForm(passwordChars)) {
                Arrays.fill(kek, 0.toByte())
                kek = CryptoEngine.deriveKeyArgon2id(
                    passwordChars = passwordChars,
                    salt = envelope.kdfSalt,
                    params = params,
                    normalizeUnicodeNfc = false
                )
                payload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                    kekBytes = kek,
                    nonce = envelope.envelopeNonce,
                    slotId = envelope.slotId,
                    envelopeVersion = envelope.envelopeVersion,
                    params = params,
                    wrappedCiphertext = envelope.wrappedPayloadCiphertext
                )
            }
            if (payload != null) {
                succeeded = true
                payload to kek!!
            } else {
                null
            }
        } finally {
            if (!succeeded) {
                kek?.let { Arrays.fill(it, 0.toByte()) }
            }
        }
    }

    private fun unwrapEnvelopeWithLegacyFallback(
        passwordChars: CharArray,
        envelope: VaultEnvelopeEntity
    ): CryptoEngine.UnwrappedEnvelopePayload? {
        val pair = unwrapEnvelopeWithKekAndLegacyFallback(passwordChars, envelope) ?: return null
        Arrays.fill(pair.second, 0.toByte())
        return pair.first
    }

    /**
     * Provisions Decoy Mode (Slot 1) after verifying Slot 0 password.
     */
    suspend fun provisionDecoyVault(
        primaryPasswordChars: CharArray,
        decoyPasswordChars: CharArray,
        expectedSessionId: Long? = null
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                val activeSession = sessionManager.requireUnlockedSession()
                if (expectedSessionId != null) {
                    require(activeSession.sessionId == expectedSessionId) { "Vault session changed." }
                }
                require(activeSession.slotId == VaultSessionManager.REAL_SLOT) { "Unlock the main vault to manage security settings." }
                val policy = PasswordPolicy.validateNewPassword(decoyPasswordChars, "Decoy password")
                require(policy.isValid) { policy.errorMessage ?: "Invalid decoy password." }
                require(!primaryPasswordChars.contentEquals(decoyPasswordChars) &&
                    java.text.Normalizer.normalize(String(primaryPasswordChars), java.text.Normalizer.Form.NFC) !=
                    java.text.Normalizer.normalize(String(decoyPasswordChars), java.text.Normalizer.Form.NFC)) { "Choose a different vault password." }
            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) ?: return@withLock false
            dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT) ?: return@withLock false

            // Ensure the proposed decoy password does not match the primary vault envelope (including legacy non-NFC).
            val collisionWithReal = unwrapEnvelopeWithLegacyFallback(decoyPasswordChars, realEnv)
            if (collisionWithReal != null) {
                collisionWithReal.wipe()
                throw IllegalArgumentException("Choose a different vault password.")
            }

            // Verify primary password first (supporting legacy non-NFC passwords too)
            val realParams = CryptoEngine.KdfParams(
                algorithm = realEnv.kdfAlgorithm,
                memoryKb = realEnv.kdfMemoryKb,
                iterations = realEnv.kdfIterations,
                parallelism = realEnv.kdfParallelism
            )
            val unwrappedReal = unwrapEnvelopeWithKekAndLegacyFallback(primaryPasswordChars, realEnv)
                ?: return@withLock false
            val realPayload = unwrappedReal.first
            val effectiveRealKek = unwrappedReal.second
            if (!realPayload.isActiveVault) {
                Arrays.fill(effectiveRealKek, 0.toByte())
                realPayload.wipe()
                return@withLock false
            }

            var decoyKek: ByteArray? = null
            var decoyDek: ByteArray? = null
            try {
                // Update Slot 0 envelope to set decoyPolicyFlag = 1 and clear biometric
                val updatedRealPayload = realPayload.copy(decoyPolicyFlag = CryptoEngine.DECOY_POLICY_ENABLED)
                val newRealNonce = CryptoEngine.generateNonce()
                val newWrappedReal = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = effectiveRealKek,
                    nonce = newRealNonce,
                    slotId = VaultSessionManager.REAL_SLOT,
                    envelopeVersion = realEnv.envelopeVersion,
                    params = realParams,
                    payload = updatedRealPayload
                )

                val updatedRealEnv = realEnv.copy(
                    envelopeNonce = newRealNonce,
                    wrappedPayloadCiphertext = newWrappedReal,
                    biometricNonce = null,
                    biometricWrappedDek = null
                )

                // Provision Slot 1 (Decoy)
                val decoyParams = CryptoEngine.KdfParams()
                val decoySalt = CryptoEngine.generateSalt()
                val decoyNonce = CryptoEngine.generateNonce()
                decoyDek = CryptoEngine.generateDek()
                decoyKek = CryptoEngine.deriveKeyArgon2id(decoyPasswordChars, decoySalt, decoyParams)

                val now = System.currentTimeMillis()
                val decoyPayload = CryptoEngine.UnwrappedEnvelopePayload(
                    slotRoleFlag = CryptoEngine.SLOT_ROLE_ACTIVE,
                    decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                    createdAtEpochMs = now,
                    rotatedAtEpochMs = now,
                    dekBytes = decoyDek
                )
                val wrappedDecoy = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = decoyKek,
                    nonce = decoyNonce,
                    slotId = VaultSessionManager.DECOY_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    params = decoyParams,
                    payload = decoyPayload
                )

                val updatedDecoyEnv = VaultEnvelopeEntity(
                    slotId = VaultSessionManager.DECOY_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    kdfAlgorithm = decoyParams.algorithm,
                    kdfSalt = decoySalt,
                    kdfMemoryKb = decoyParams.memoryKb,
                    kdfIterations = decoyParams.iterations,
                    kdfParallelism = decoyParams.parallelism,
                    envelopeNonce = decoyNonce,
                    wrappedPayloadCiphertext = wrappedDecoy
                )

                // Default folders for Decoy slot
                val decoyFolders = listOf(
                    VaultFolder(
                        id = UUID.randomUUID().toString(),
                        name = VaultFolder.DEFAULT_FOLDER_NAME,
                        scope = FolderScope.NOTES,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now
                    ),
                    VaultFolder(
                        id = UUID.randomUUID().toString(),
                        name = VaultFolder.DEFAULT_FOLDER_NAME,
                        scope = FolderScope.CREDENTIALS,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now
                    )
                )
                val seedRecords = decoyFolders.map { folder ->
                    val encoded = VaultRecordCodec.encode(folder)
                    val nonce = CryptoEngine.generateNonce()
                    val aad = CryptoEngine.buildRecordAad(VaultSessionManager.DECOY_SLOT, folder.id)
                    val cipher = CryptoEngine.encryptAesGcm(decoyDek, nonce, encoded, aad)
                    EncryptedRecordEntity(
                        recordId = folder.id,
                        vaultSlot = VaultSessionManager.DECOY_SLOT,
                        schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                        nonce = nonce,
                        ciphertext = cipher
                    )
                }

                require(sessionManager.requireUnlockedSession().sessionId == activeSession.sessionId) { "Vault session changed." }
                dao.provisionOrResetDecoyAtomically(
                    updatedRealEnvelope = updatedRealEnv,
                    updatedDecoyEnvelope = updatedDecoyEnv,
                    decoySlotId = VaultSessionManager.DECOY_SLOT,
                    seedRecords = seedRecords
                )
                BiometricKeystoreManager.deleteBiometricKey()
                sessionManager.refreshRealDecoyPolicy(activeSession.sessionId, true)
                true
            } finally {
                Arrays.fill(effectiveRealKek, 0.toByte())
                realPayload.wipe()
                decoyKek?.let { Arrays.fill(it, 0.toByte()) }
                decoyDek?.let { Arrays.fill(it, 0.toByte()) }
            }
            }
        }
    }

    /**
     * Disables Decoy Mode and wipes Slot 1 records atomically.
     */
    suspend fun disableDecoyVault(
        primaryPasswordChars: CharArray,
        expectedSessionId: Long? = null
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                val activeSession = sessionManager.requireUnlockedSession()
                if (expectedSessionId != null) {
                    require(activeSession.sessionId == expectedSessionId) { "Vault session changed." }
                }
                require(activeSession.slotId == VaultSessionManager.REAL_SLOT) { "Unlock the main vault to manage security settings." }
            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) ?: return@withLock false
            val decoyEnv = dao.getEnvelopeForSlot(VaultSessionManager.DECOY_SLOT) ?: return@withLock false

            val realParams = CryptoEngine.KdfParams(
                algorithm = realEnv.kdfAlgorithm,
                memoryKb = realEnv.kdfMemoryKb,
                iterations = realEnv.kdfIterations,
                parallelism = realEnv.kdfParallelism
            )
            val unwrappedReal = unwrapEnvelopeWithKekAndLegacyFallback(primaryPasswordChars, realEnv)
                ?: return@withLock false
            val realPayload = unwrappedReal.first
            val effectiveRealKek = unwrappedReal.second
            if (!realPayload.isActiveVault) {
                Arrays.fill(effectiveRealKek, 0.toByte())
                realPayload.wipe()
                return@withLock false
            }

            var dummyKek: ByteArray? = null
            var dummyDek: ByteArray? = null
            try {
                val updatedRealPayload = realPayload.copy(decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED)
                val newRealNonce = CryptoEngine.generateNonce()
                val newWrappedReal = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = effectiveRealKek,
                    nonce = newRealNonce,
                    slotId = VaultSessionManager.REAL_SLOT,
                    envelopeVersion = realEnv.envelopeVersion,
                    params = realParams,
                    payload = updatedRealPayload
                )

                val updatedRealEnv = realEnv.copy(
                    envelopeNonce = newRealNonce,
                    wrappedPayloadCiphertext = newWrappedReal
                )

                // Sealed dummy envelope for Slot 1
                dummyKek = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)
                dummyDek = CryptoEngine.generateDek()
                val dummySalt = CryptoEngine.generateSalt()
                val dummyNonce = CryptoEngine.generateNonce()
                val dummyParams = CryptoEngine.KdfParams()
                val now = System.currentTimeMillis()

                val dummyPayload = CryptoEngine.UnwrappedEnvelopePayload(
                    slotRoleFlag = CryptoEngine.SLOT_ROLE_DUMMY,
                    decoyPolicyFlag = CryptoEngine.DECOY_POLICY_DISABLED,
                    createdAtEpochMs = now,
                    rotatedAtEpochMs = now,
                    dekBytes = dummyDek
                )
                val wrappedDecoy = CryptoEngine.wrapEnvelopePayload(
                    kekBytes = dummyKek,
                    nonce = dummyNonce,
                    slotId = VaultSessionManager.DECOY_SLOT,
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    params = dummyParams,
                    payload = dummyPayload
                )

                val updatedDecoyEnv = decoyEnv.copy(
                    envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                    kdfAlgorithm = dummyParams.algorithm,
                    kdfSalt = dummySalt,
                    kdfMemoryKb = dummyParams.memoryKb,
                    kdfIterations = dummyParams.iterations,
                    kdfParallelism = dummyParams.parallelism,
                    envelopeNonce = dummyNonce,
                    wrappedPayloadCiphertext = wrappedDecoy,
                    biometricNonce = null,
                    biometricWrappedDek = null
                )

                val decoyMediaFiles = dao.getAllMediaFileEntitiesForSlot(VaultSessionManager.DECOY_SLOT)
                val decoyDocFiles = dao.getAllDocumentFileEntitiesForSlot(VaultSessionManager.DECOY_SLOT)
                val candidateObsoleteDecoyFiles = buildList<File> {
                    decoyMediaFiles.forEach { entity ->
                        runCatching { VaultFileSafety.requireWithin(filesDir, File(filesDir, entity.relativeMediaPath)) }.getOrNull()?.let { add(it) }
                        runCatching { VaultFileSafety.requireWithin(filesDir, File(filesDir, entity.relativeThumbPath)) }.getOrNull()?.let { add(it) }
                    }
                    decoyDocFiles.forEach { entity ->
                        runCatching { VaultFileSafety.requireWithin(filesDir, File(filesDir, entity.relativeFilePath)) }.getOrNull()?.let { add(it) }
                    }
                }

                require(sessionManager.requireUnlockedSession().sessionId == activeSession.sessionId) { "Vault session changed." }
                dao.disableDecoyAtomically(
                    updatedRealEnvelope = updatedRealEnv,
                    dummyDecoyEnvelope = updatedDecoyEnv,
                    decoySlotId = VaultSessionManager.DECOY_SLOT
                )
                sessionManager.refreshRealDecoyPolicy(activeSession.sessionId, false)

                // Clean orphaned Slot 1 ciphertext files only after the atomic DB commit succeeds,
                // strictly protecting any path referenced by Slot 0.
                runCatching {
                    val authoritativePaths = getAuthoritativeReferencedCanonicalPaths()
                    for (obsolete in candidateObsoleteDecoyFiles) {
                        val canon = runCatching { obsolete.canonicalPath }.getOrNull()
                        if (obsolete.exists() && canon != null && !authoritativePaths.contains(canon)) {
                            obsolete.delete()
                        }
                    }
                }
                true
            } finally {
                Arrays.fill(effectiveRealKek, 0.toByte())
                realPayload.wipe()
                dummyKek?.let { Arrays.fill(it, 0.toByte()) }
                dummyDek?.let { Arrays.fill(it, 0.toByte()) }
            }
            }
        }
    }

    /**
     * Rotates the Master Password for Slot 0 (Real Vault) non-destructively,
     * re-wrapping the existing DEK so existing encrypted records remain valid.
     */
    suspend fun rotateMasterPassword(
        currentPasswordChars: CharArray,
        newPasswordChars: CharArray
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                val policy = PasswordPolicy.validateNewPassword(newPasswordChars, "Master password")
                require(policy.isValid) { policy.errorMessage ?: "Invalid new master password." }
            val realEnv = dao.getEnvelopeForSlot(VaultSessionManager.REAL_SLOT) ?: return@withLock false
            val realParams = CryptoEngine.KdfParams(
                algorithm = realEnv.kdfAlgorithm,
                memoryKb = realEnv.kdfMemoryKb,
                iterations = realEnv.kdfIterations,
                parallelism = realEnv.kdfParallelism
            )
            val currentKek = CryptoEngine.deriveKeyArgon2id(currentPasswordChars, realEnv.kdfSalt, realParams)
            val payload = CryptoEngine.unwrapEnvelopePayloadOrNull(
                kekBytes = currentKek,
                nonce = realEnv.envelopeNonce,
                slotId = VaultSessionManager.REAL_SLOT,
                envelopeVersion = realEnv.envelopeVersion,
                params = realParams,
                wrappedCiphertext = realEnv.wrappedPayloadCiphertext
            )
            Arrays.fill(currentKek, 0.toByte())
            if (payload == null) {
                return@withLock false
            }

            val newSalt = CryptoEngine.generateSalt()
            val newNonce = CryptoEngine.generateNonce()
            val newParams = CryptoEngine.KdfParams()
            val newKek = CryptoEngine.deriveKeyArgon2id(newPasswordChars, newSalt, newParams)

            val updatedPayload = payload.copy(rotatedAtEpochMs = System.currentTimeMillis())
            val newWrapped = CryptoEngine.wrapEnvelopePayload(
                kekBytes = newKek,
                nonce = newNonce,
                slotId = VaultSessionManager.REAL_SLOT,
                envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                params = newParams,
                payload = updatedPayload
            )
            Arrays.fill(newKek, 0.toByte())
            payload.wipe()

            val updatedRealEnv = realEnv.copy(
                envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                kdfAlgorithm = newParams.algorithm,
                kdfSalt = newSalt,
                kdfMemoryKb = newParams.memoryKb,
                kdfIterations = newParams.iterations,
                kdfParallelism = newParams.parallelism,
                envelopeNonce = newNonce,
                wrappedPayloadCiphertext = newWrapped,
                biometricNonce = null,
                biometricWrappedDek = null
            )
            dao.upsertEnvelope(updatedRealEnv)
            BiometricKeystoreManager.deleteBiometricKey()
            true
            }
        }
    }

    // ============================================================================================
    // Encrypted CRUD Operations
    // ============================================================================================

    data class LoadedVaultItems(
        val items: List<VaultItem>,
        val corruptedCount: Int = 0
    )

    suspend fun getAllItemsForActiveSlotWithAudit(expectedSessionId: Long? = null): LoadedVaultItems = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val records = dao.getRecordsForSlot(session.slotId)
        val dek = session.borrowDekCopy()
        val items = mutableListOf<VaultItem>()
        var corrupted = 0
        try {
            for (record in records) {
                try {
                    val aad = CryptoEngine.buildRecordAad(session.slotId, record.recordId, record.schemaVersion)
                    val plaintext = CryptoEngine.decryptAesGcm(
                        keyBytes = dek,
                        nonce = record.nonce,
                        ciphertext = record.ciphertext,
                        aad = aad
                    )
                    items.add(VaultRecordCodec.decode(plaintext))
                } catch (e: Exception) {
                    corrupted++
                    com.tpeditz.privatevault.v2.security.SafeVaultLogger.w(
                        "VaultRepo",
                        "Record ${record.recordId} failed decryption/decoding in slot ${session.slotId}"
                    )
                }
            }
        } finally {
            Arrays.fill(dek, 0.toByte())
        }
        require(sessionManager.getCurrentSessionId() == session.sessionId) { "Vault session changed." }
        LoadedVaultItems(items = items, corruptedCount = corrupted)
    }

    suspend fun getAllItemsForActiveSlot(expectedSessionId: Long? = null): List<VaultItem> = withContext(Dispatchers.IO) {
        getAllItemsForActiveSlotWithAudit(expectedSessionId).items
    }

    /**
     * Loads all vault records for backup and fails clearly if any record cannot be authenticated
     * or decoded so callers never silently produce incomplete backups.
     */
    suspend fun getAllItemsForBackupOrThrow(expectedSessionId: Long? = null): List<VaultItem> = withContext(Dispatchers.IO) {
        val loaded = getAllItemsForActiveSlotWithAudit(expectedSessionId)
        if (loaded.corruptedCount > 0) {
            throw CorruptedVaultRecordsException(
                corruptedCount = loaded.corruptedCount,
                message = "Some vault items could not be read. Your backup was not replaced."
            )
        }
        loaded.items
    }

    suspend fun saveItem(item: VaultItem, expectedSessionId: Long? = null): Unit = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            saveItemLocked(item, expectedSessionId)
        }
    }

    private suspend fun saveItemLocked(item: VaultItem, expectedSessionId: Long? = null) {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val dek = session.borrowDekCopy()
        try {
            // Check if password changed on credential to record encrypted password history
            var itemToSave = item
            if (item is CredentialRecord) {
                val existingRecord = dao.getRecordById(session.slotId, item.id)
                if (existingRecord != null) {
                    val aad = CryptoEngine.buildRecordAad(session.slotId, existingRecord.recordId, existingRecord.schemaVersion)
                    val oldPlain = runCatching {
                        CryptoEngine.decryptAesGcm(dek, existingRecord.nonce, existingRecord.ciphertext, aad)
                    }.getOrNull()
                    if (oldPlain != null) {
                        val oldCred = VaultRecordCodec.decode(oldPlain) as? CredentialRecord
                        if (oldCred != null && oldCred.password != item.password && oldCred.password.isNotBlank()) {
                            val newHist = oldCred.passwordHistory.toMutableList()
                            newHist.add(0, PasswordHistoryEntry(password = oldCred.password))
                            // Cap history to 10 entries
                            val cappedHist = if (newHist.size > 10) newHist.subList(0, 10) else newHist
                            itemToSave = item.copy(passwordHistory = cappedHist)
                        }
                    }
                }
            }

            val encoded = VaultRecordCodec.encode(itemToSave)
            val nonce = CryptoEngine.generateNonce()
            val aad = CryptoEngine.buildRecordAad(session.slotId, itemToSave.id)
            val ciphertext = CryptoEngine.encryptAesGcm(
                keyBytes = dek,
                nonce = nonce,
                plaintext = encoded,
                aad = aad
            )
            val entity = EncryptedRecordEntity(
                recordId = itemToSave.id,
                vaultSlot = session.slotId,
                schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                nonce = nonce,
                ciphertext = ciphertext
            )
            dao.upsertRecord(entity)
        } finally {
            Arrays.fill(dek, 0.toByte())
        }
    }

    suspend fun deleteItem(itemId: String, expectedSessionId: Long? = null): Unit = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val session = sessionManager.requireUnlockedSession()
            if (expectedSessionId != null && session.sessionId != expectedSessionId) {
                throw IllegalStateException("Vault session changed before delete completed.")
            }
            // If media, delete DB records atomically first, then delete physical files
            val mediaEntity = dao.getMediaFileEntity(session.slotId, itemId)
            if (mediaEntity != null) {
                dao.deleteMediaRecordAndEntityAtomically(session.slotId, itemId)
                val mediaFile = File(filesDir, mediaEntity.relativeMediaPath)
                val thumbFile = File(filesDir, mediaEntity.relativeThumbPath)
                runCatching { mediaFile.delete() }
                runCatching { thumbFile.delete() }
                return@withLock
            }

            // If document, delete DB records atomically first, then delete physical file
            val docEntity = dao.getDocumentFileEntity(session.slotId, itemId)
            if (docEntity != null) {
                dao.deleteDocumentRecordAndEntityAtomically(session.slotId, itemId)
                val docFile = File(filesDir, docEntity.relativeFilePath)
                runCatching { docFile.delete() }
                return@withLock
            }

            dao.deleteRecord(session.slotId, itemId)
        }
    }

    /**
     * Permanently deletes a Note or Credential only if the persisted, authenticated record
     * in the originating session's slot matches [expectedClass] and currently has `isTrashed == true`.
     * Returns `false` if the record is missing, unreadable, wrong-type, or no longer in Trash.
     */
    suspend fun deleteTrashedNoteOrCredential(
        itemId: String,
        expectedClass: kotlin.reflect.KClass<out VaultItem>,
        expectedSessionId: Long? = null
    ): Boolean = changeTrashedRecord(itemId, expectedClass, expectedSessionId, restore = false)

    suspend fun restoreTrashedRecord(
        itemId: String,
        expectedClass: kotlin.reflect.KClass<out VaultItem>,
        expectedSessionId: Long
    ): Boolean = changeTrashedRecord(itemId, expectedClass, expectedSessionId, restore = true)

    private suspend fun changeTrashedRecord(
        itemId: String,
        expectedClass: kotlin.reflect.KClass<out VaultItem>,
        expectedSessionId: Long?,
        restore: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val session = sessionManager.requireUnlockedSession()
            if (expectedSessionId != null && session.sessionId != expectedSessionId) {
                throw IllegalStateException("Vault session changed before delete completed.")
            }
            val entity = dao.getRecordById(session.slotId, itemId) ?: return@withLock false
            val dek = session.borrowDekCopy()
            var plaintext: ByteArray? = null
            try {
                val aad = CryptoEngine.buildRecordAad(
                    vaultSlot = session.slotId,
                    recordId = entity.recordId,
                    schemaVersion = entity.schemaVersion
                )
                plaintext = runCatching {
                    CryptoEngine.decryptAesGcm(dek, entity.nonce, entity.ciphertext, aad)
                }.getOrNull() ?: return@withLock false
                val decoded = runCatching { VaultRecordCodec.decode(plaintext) }.getOrNull()
                    ?: return@withLock false
                val isExpectedAndTrashed = when {
                    expectedClass == NoteRecord::class && decoded is NoteRecord -> decoded.isTrashed
                    expectedClass == CredentialRecord::class && decoded is CredentialRecord -> decoded.isTrashed
                    else -> false
                }
                if (!isExpectedAndTrashed) {
                    return@withLock false
                }
                val currentSession = sessionManager.requireUnlockedSession()
                if (currentSession.sessionId != session.sessionId ||
                    (expectedSessionId != null && currentSession.sessionId != expectedSessionId)
                ) {
                    throw IllegalStateException("Vault session changed before delete completed.")
                }
                if (restore) {
                    val now = System.currentTimeMillis()
                    val restored = when (decoded) {
                        is NoteRecord -> decoded.copy(isTrashed = false, updatedAtEpochMs = now)
                        is CredentialRecord -> decoded.copy(isTrashed = false, updatedAtEpochMs = now)
                        else -> return@withLock false
                    }
                    saveItemLocked(restored, session.sessionId)
                } else {
                    dao.deleteRecord(session.slotId, itemId)
                }
                true
            } finally {
                Arrays.fill(dek, 0.toByte())
                plaintext?.let { Arrays.fill(it, 0.toByte()) }
            }
        }
    }

    /**
     * Imports visual media (photo or video) from Storage Access Framework Uri, encrypting chunks with
     * authenticated AES-256-GCM and verifying every single chunk before committing to database.
     */
    suspend fun importVisualMediaFromUri(
        uri: Uri,
        expectedSessionId: Long? = null,
        onProgress: (processedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): MediaRecord = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val slotId = session.slotId

        var fileName = "media_${System.currentTimeMillis()}"
        var fileSize = -1L
        val contentResolver = context?.contentResolver ?: throw IllegalStateException("Context required for contentResolver access")
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx != -1) fileName = sanitizeImportDisplayName(cursor.getString(nameIdx), fileName)
                if (sizeIdx != -1) fileSize = cursor.getLong(sizeIdx)
            }
        }

        val resolvedMime = contentResolver.getType(uri).orEmpty()
        val isVideo = resolvedMime.startsWith("video/") ||
            fileName.endsWith(".mp4", ignoreCase = true) ||
            fileName.endsWith(".mkv", ignoreCase = true) ||
            fileName.endsWith(".mov", ignoreCase = true) ||
            fileName.endsWith(".webm", ignoreCase = true)

        val mediaKind = if (isVideo) MediaKind.VIDEO else MediaKind.PHOTO
        val mimeType = resolvedMime.ifBlank { if (isVideo) "video/mp4" else "image/jpeg" }

        if (fileSize <= 0L) {
            val count = contentResolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(65536)
                var total = 0L
                var read: Int
                while (stream.read(buf).also { read = it } != -1) {
                    total += read
                }
                total
            } ?: 0L
            fileSize = count
        }
        require(fileSize > 0L) { "Cannot import empty (0-byte) media file." }

        val mediaId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val fileMediaKey = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)
        val thumbnailKey = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)

        val mediaDir = File(filesDir, "media").apply { mkdirs() }
        val thumbsDir = File(filesDir, "thumbs").apply { mkdirs() }

        val relativeMediaPath = "media/$mediaId.pvmedia"
        val relativeThumbPath = "thumbs/$mediaId.pvthumb"

        val tempMediaFile = File(mediaDir, "$mediaId.tmp")
        val tempThumbFile = File(thumbsDir, "$mediaId.tmp")
        val finalMediaFile = File(filesDir, relativeMediaPath)
        val finalThumbFile = File(filesDir, relativeThumbPath)

        var widthPx = 0
        var heightPx = 0
        var durationMs = 0L

        // Generate downsampled thumbnail in memory
        val thumbBytes = ByteArrayOutputStream().use { baos ->
            if (isVideo) {
                val retriever = MediaMetadataRetriever()
                try {
                    context?.let { retriever.setDataSource(it, uri) }
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val frame = retriever.getFrameAtTime(0)
                    if (frame != null) {
                        widthPx = frame.width
                        heightPx = frame.height
                        val scaled = Bitmap.createScaledBitmap(frame, 160, 160, true)
                        scaled.compress(Bitmap.CompressFormat.PNG, 85, baos)
                    }
                } catch (e: Exception) {
                    SafeVaultLogger.w("MediaImport", "Failed video thumbnail extract", e)
                } finally {
                    runCatching { retriever.release() }
                }
            } else {
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, opts)
                        widthPx = opts.outWidth
                        heightPx = opts.outHeight
                    }
                    if (widthPx > 0 && heightPx > 0) {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            val opts = BitmapFactory.Options().apply {
                                var sample = 1
                                while (widthPx / sample > 320 || heightPx / sample > 320) {
                                    sample *= 2
                                }
                                inSampleSize = sample
                            }
                            val bitmap = BitmapFactory.decodeStream(stream, null, opts)
                            try {
                                bitmap?.compress(Bitmap.CompressFormat.PNG, 85, baos)
                            } finally {
                                bitmap?.recycle()
                            }
                        }
                    } else {
                        widthPx = 0
                        heightPx = 0
                    }
                } catch (e: Exception) {
                    SafeVaultLogger.w("MediaImport", "Failed photo thumbnail extract", e)
                }
            }
            val out = baos.toByteArray()
            if (out.isNotEmpty()) out else {
                val fallbackBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                val fbBaos = ByteArrayOutputStream()
                fallbackBmp.compress(Bitmap.CompressFormat.PNG, 50, fbBaos)
                fbBaos.toByteArray()
            }
        }

        var committed = false
        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                StreamingMediaCryptoEngine.encryptStreamToMediaFile(
                    inputStream = inputStream,
                    expectedPlaintextSize = fileSize,
                    targetFile = tempMediaFile,
                    mediaId = mediaId,
                    vaultSlot = slotId,
                    fileMediaKey = fileMediaKey,
                    onProgress = onProgress
                )
            } ?: throw IllegalStateException("Could not open input stream for $uri")

            val encThumb = StreamingMediaCryptoEngine.encryptThumbnail(
                thumbnailPngBytes = thumbBytes,
                mediaId = mediaId,
                vaultSlot = slotId,
                thumbKey = thumbnailKey
            )
            Arrays.fill(thumbBytes, 0.toByte())
            FileOutputStream(tempThumbFile).use { fos ->
                fos.write(encThumb)
                fos.flush()
                fos.fd.sync()
            }

            val report = StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                encryptedFile = tempMediaFile,
                mediaId = mediaId,
                vaultSlot = slotId,
                fileMediaKey = fileMediaKey
            )

            currentCoroutineContext().ensureActive()
            atomicReplaceFile(tempMediaFile, finalMediaFile, "media")
            atomicReplaceFile(tempThumbFile, finalThumbFile, "thumbnail")

            val mediaRecord = MediaRecord(
                id = mediaId,
                title = fileName,
                originalFileName = fileName,
                mimeType = mimeType,
                mediaKind = mediaKind,
                originalSizeBytes = report.header.totalPlaintextBytes,
                encryptedSizeBytes = report.encryptedFileBytes,
                chunkCount = report.header.totalChunks,
                formatVersion = report.header.formatVersion,
                widthPx = widthPx,
                heightPx = heightPx,
                durationMs = durationMs,
                fileMediaKeyBase64 = Base64.toBase64String(fileMediaKey),
                thumbnailKeyBase64 = Base64.toBase64String(thumbnailKey),
                ciphertextSha256Hex = report.ciphertextSha256Hex,
                createdAtEpochMs = now,
                updatedAtEpochMs = now
            )

            val committedEntity = EncryptedMediaFileEntity(
                vaultSlot = slotId,
                mediaId = mediaId,
                formatVersion = report.header.formatVersion,
                relativeMediaPath = relativeMediaPath,
                relativeThumbPath = relativeThumbPath,
                encryptedSizeBytes = report.encryptedFileBytes,
                chunkCount = report.header.totalChunks,
                ciphertextSha256 = report.ciphertextSha256Hex,
                importStatus = EncryptedMediaFileEntity.IMPORT_STATUS_COMMITTED,
                createdAtEpochMs = now
            )

            val dek = session.borrowDekCopy()
            try {
                val recordAad = CryptoEngine.buildRecordAad(slotId, mediaId, CryptoEngine.RECORD_SCHEMA_VERSION)
                val recordBytes = VaultRecordCodec.encode(mediaRecord)
                val nonce = CryptoEngine.generateNonce()
                val cipher = CryptoEngine.encryptAesGcm(dek, nonce, recordBytes, recordAad)
                val recordEntity = EncryptedRecordEntity(
                    vaultSlot = slotId,
                    recordId = mediaId,
                    schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                    nonce = nonce,
                    ciphertext = cipher
                )
                dao.commitVerifiedMediaAtomically(recordEntity, committedEntity)
                committed = true
            } finally {
                Arrays.fill(dek, 0.toByte())
            }

            mediaRecord
        } finally {
            Arrays.fill(fileMediaKey, 0.toByte())
            Arrays.fill(thumbnailKey, 0.toByte())
            if (!committed) {
                tempMediaFile.delete()
                tempThumbFile.delete()
                finalMediaFile.delete()
                finalThumbFile.delete()
                dao.deleteMediaFileEntity(slotId, mediaId)
            }
        }
        }
    }

    /**
     * Imports an encrypted document from Storage Access Framework Uri, chunked with AES-256-GCM.
     */
    suspend fun importDocumentFromUri(
        uri: Uri,
        expectedSessionId: Long? = null,
        onProgress: (processedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): DocumentRecord = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val slotId = session.slotId

        var fileName = "document_${System.currentTimeMillis()}"
        var fileSize = -1L
        val contentResolver = context?.contentResolver ?: throw IllegalStateException("Context required for contentResolver access")
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx != -1) fileName = sanitizeImportDisplayName(cursor.getString(nameIdx), fileName)
                if (sizeIdx != -1) fileSize = cursor.getLong(sizeIdx)
            }
        }

        val mimeType = contentResolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }

        if (fileSize <= 0L) {
            val count = contentResolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(65536)
                var total = 0L
                var read: Int
                while (stream.read(buf).also { read = it } != -1) {
                    total += read
                }
                total
            } ?: 0L
            fileSize = count
        }
        require(fileSize > 0L) { "Cannot import empty document." }

        val docId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val fileKey = CryptoEngine.randomBytes(CryptoEngine.DEK_BYTES)

        val docDir = File(filesDir, "documents").apply { mkdirs() }
        val relativeDocPath = "documents/$docId.pvdoc"

        val tempDocFile = File(docDir, "$docId.tmp")
        val finalDocFile = File(filesDir, relativeDocPath)

        var committed = false
        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                StreamingMediaCryptoEngine.encryptStreamToMediaFile(
                    inputStream = inputStream,
                    expectedPlaintextSize = fileSize,
                    targetFile = tempDocFile,
                    mediaId = docId,
                    vaultSlot = slotId,
                    fileMediaKey = fileKey,
                    onProgress = onProgress
                )
            } ?: throw IllegalStateException("Could not open input stream for $uri")

            val report = StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                encryptedFile = tempDocFile,
                mediaId = docId,
                vaultSlot = slotId,
                fileMediaKey = fileKey
            )

            currentCoroutineContext().ensureActive()
            atomicReplaceFile(tempDocFile, finalDocFile, "document")

            val docRecord = DocumentRecord(
                id = docId,
                title = fileName,
                originalFileName = fileName,
                mimeType = mimeType,
                originalSizeBytes = report.header.totalPlaintextBytes,
                encryptedSizeBytes = report.encryptedFileBytes,
                chunkCount = report.header.totalChunks,
                formatVersion = report.header.formatVersion,
                fileKeyBase64 = Base64.toBase64String(fileKey),
                ciphertextSha256Hex = report.ciphertextSha256Hex,
                createdAtEpochMs = now,
                updatedAtEpochMs = now
            )

            val committedEntity = EncryptedDocumentFileEntity(
                vaultSlot = slotId,
                documentId = docId,
                formatVersion = report.header.formatVersion,
                relativeFilePath = relativeDocPath,
                encryptedSizeBytes = report.encryptedFileBytes,
                chunkCount = report.header.totalChunks,
                ciphertextSha256 = report.ciphertextSha256Hex,
                importStatus = EncryptedDocumentFileEntity.IMPORT_STATUS_COMMITTED,
                createdAtEpochMs = now
            )

            val dek = session.borrowDekCopy()
            try {
                val recordAad = CryptoEngine.buildRecordAad(slotId, docId, CryptoEngine.RECORD_SCHEMA_VERSION)
                val recordBytes = VaultRecordCodec.encode(docRecord)
                val nonce = CryptoEngine.generateNonce()
                val cipher = CryptoEngine.encryptAesGcm(dek, nonce, recordBytes, recordAad)
                val recordEntity = EncryptedRecordEntity(
                    vaultSlot = slotId,
                    recordId = docId,
                    schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                    nonce = nonce,
                    ciphertext = cipher
                )
                dao.commitVerifiedDocumentAtomically(recordEntity, committedEntity)
                committed = true
            } finally {
                Arrays.fill(dek, 0.toByte())
            }

            docRecord
        } finally {
            Arrays.fill(fileKey, 0.toByte())
            if (!committed) {
                tempDocFile.delete()
                finalDocFile.delete()
                dao.deleteDocumentFileEntity(slotId, docId)
            }
        }
        }
    }

    suspend fun loadDecryptedPhotoBytes(mediaRecord: MediaRecord): ByteArray = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        val initialSessionId = session.sessionId
        val mediaEntity = dao.getMediaFileEntity(session.slotId, mediaRecord.id)
        val mediaFile = if (mediaEntity != null) {
            File(filesDir, mediaEntity.relativeMediaPath)
        } else {
            File(filesDir, "media/${mediaRecord.id}.pvmedia").let {
                if (it.exists()) it else File(filesDir, "encrypted_media_${mediaRecord.id}.pvm")
            }
        }
        require(mediaFile.exists()) { "Encrypted media file not found on disk." }
        val fileMediaKey = Base64.decode(mediaRecord.fileMediaKeyBase64)
        try {
            currentCoroutineContext().ensureActive()
            val plain = StreamingMediaCryptoEngine.decryptEntireMediaFile(
                encryptedFile = mediaFile,
                mediaId = mediaRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileMediaKey
            )
            val active = sessionManager.getActiveSession()
            if (active == null || active.sessionId != initialSessionId || active.isWiped) {
                Arrays.fill(plain, 0.toByte())
                throw IllegalStateException("Vault session changed or locked.")
            }
            plain
        } finally {
            Arrays.fill(fileMediaKey, 0.toByte())
        }
    }

    suspend fun openEncryptedVideoDataSource(
        mediaRecord: MediaRecord
    ): StreamingMediaCryptoEngine.EncryptedChunkMediaDataSource = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        val initialSessionId = session.sessionId
        val mediaEntity = dao.getMediaFileEntity(session.slotId, mediaRecord.id)
        val mediaFile = if (mediaEntity != null) {
            File(filesDir, mediaEntity.relativeMediaPath)
        } else {
            File(filesDir, "media/${mediaRecord.id}.pvmedia")
        }
        require(mediaFile.exists()) { "Encrypted video file not found." }
        val fileMediaKey = Base64.decode(mediaRecord.fileMediaKeyBase64)
        try {
            StreamingMediaCryptoEngine.EncryptedChunkMediaDataSource(
                mediaFile = mediaFile,
                mediaId = mediaRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileMediaKey,
                isSessionValid = {
                    val active = sessionManager.getActiveSession()
                    active != null && active.sessionId == initialSessionId && !active.isWiped
                }
            )
        } finally {
            Arrays.fill(fileMediaKey, 0.toByte())
        }
    }

    private fun sanitizeImportDisplayName(raw: String?, fallback: String): String {
        val cleaned = raw
            ?.replace('\\', '_')
            ?.replace('/', '_')
            ?.replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            ?.trim()
            .orEmpty()
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned.take(180)
    }

    private fun atomicReplaceFile(sourceTemp: File, targetFinal: File, label: String) {
        if (sourceTemp.renameTo(targetFinal)) return
        if (targetFinal.exists()) {
            targetFinal.delete()
        }
        check(sourceTemp.renameTo(targetFinal)) { "Failed to move verified $label file" }
    }

    suspend fun loadDecryptedThumbnailBytes(mediaRecord: MediaRecord): ByteArray = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        val initialSessionId = session.sessionId
        val mediaEntity = dao.getMediaFileEntity(session.slotId, mediaRecord.id)
        val thumbFile = if (mediaEntity != null) {
            File(filesDir, mediaEntity.relativeThumbPath)
        } else {
            File(filesDir, "thumbs/${mediaRecord.id}.pvthumb")
        }
        require(thumbFile.exists()) { "Encrypted thumbnail file not found on disk." }
        val thumbKey = Base64.decode(mediaRecord.thumbnailKeyBase64)
        try {
            currentCoroutineContext().ensureActive()
            val raw = thumbFile.readBytes()
            val magic = "PVM1".toByteArray(StandardCharsets.US_ASCII)
            val plain = if (raw.size >= 32 && raw.copyOfRange(0, 4).contentEquals(magic)) {
                StreamingMediaCryptoEngine.decryptEntireMediaFile(
                    encryptedFile = thumbFile,
                    mediaId = mediaRecord.id,
                    vaultSlot = session.slotId,
                    fileMediaKey = thumbKey
                )
            } else {
                StreamingMediaCryptoEngine.decryptThumbnail(
                    encryptedThumbBytes = raw,
                    mediaId = mediaRecord.id,
                    vaultSlot = session.slotId,
                    thumbKey = thumbKey
                )
            }
            val active = sessionManager.getActiveSession()
            if (active == null || active.sessionId != initialSessionId || active.isWiped) {
                Arrays.fill(plain, 0.toByte())
                throw IllegalStateException("Vault session changed or locked.")
            }
            plain
        } finally {
            Arrays.fill(thumbKey, 0.toByte())
        }
    }

    suspend fun loadDecryptedDocumentBytes(documentRecord: DocumentRecord): ByteArray = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        val initialSessionId = session.sessionId
        val docEntity = dao.getDocumentFileEntity(session.slotId, documentRecord.id)
        val docFile = if (docEntity != null) {
            File(filesDir, docEntity.relativeFilePath)
        } else {
            File(filesDir, "documents/${documentRecord.id}.pvdoc")
        }
        require(docFile.exists()) { "Encrypted document file not found on disk." }
        val fileKey = Base64.decode(documentRecord.fileKeyBase64)
        try {
            currentCoroutineContext().ensureActive()
            val plain = StreamingMediaCryptoEngine.decryptEntireMediaFile(
                encryptedFile = docFile,
                mediaId = documentRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileKey
            )
            val active = sessionManager.getActiveSession()
            if (active == null || active.sessionId != initialSessionId || active.isWiped) {
                Arrays.fill(plain, 0.toByte())
                throw IllegalStateException("Vault session changed or locked.")
            }
            plain
        } finally {
            Arrays.fill(fileKey, 0.toByte())
        }
    }

    /**
     * Streams at most `maxPreviewBytes` of an encrypted document for inline viewer previews
     * without loading huge files into memory.
     */
    suspend fun loadDecryptedDocumentPreviewBytes(
        documentRecord: DocumentRecord,
        maxPreviewBytes: Int = 2 * 1024 * 1024
    ): ByteArray = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        val initialSessionId = session.sessionId
        val docEntity = dao.getDocumentFileEntity(session.slotId, documentRecord.id)
        val docFile = if (docEntity != null) {
            File(filesDir, docEntity.relativeFilePath)
        } else {
            File(filesDir, "documents/${documentRecord.id}.pvdoc")
        }
        require(docFile.exists()) { "Encrypted document file not found on disk." }
        val fileKey = Base64.decode(documentRecord.fileKeyBase64)
        val out = java.io.ByteArrayOutputStream()
        try {
            currentCoroutineContext().ensureActive()
            StreamingMediaCryptoEngine.decryptMediaFileToStream(
                encryptedFile = docFile,
                outputStream = out,
                mediaId = documentRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileKey,
                maxPlaintextBytes = maxPreviewBytes.toLong()
            )
            val bytes = out.toByteArray()
            val active = sessionManager.getActiveSession()
            if (active == null || active.sessionId != initialSessionId || active.isWiped) {
                Arrays.fill(bytes, 0.toByte())
                throw IllegalStateException("Vault session changed or locked.")
            }
            bytes
        } finally {
            Arrays.fill(fileKey, 0.toByte())
        }
    }

    /**
     * Streams all decrypted chunks directly into a user-selected `OutputStream`, keeping only
     * a single 256 KiB chunk in RAM at any moment.
     */
    suspend fun exportDecryptedDocumentToStream(
        documentRecord: DocumentRecord,
        outputStream: OutputStream,
        expectedSessionId: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): Long = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val callerContext = currentCoroutineContext()
        val docEntity = dao.getDocumentFileEntity(session.slotId, documentRecord.id)
        val docFile = if (docEntity != null) {
            File(filesDir, docEntity.relativeFilePath)
        } else {
            File(filesDir, "documents/${documentRecord.id}.pvdoc")
        }
        require(docFile.exists()) { "Encrypted document file not found on disk." }
        val fileKey = Base64.decode(documentRecord.fileKeyBase64)
        try {
            val written = StreamingMediaCryptoEngine.decryptMediaFileToStream(
                encryptedFile = docFile,
                outputStream = outputStream,
                mediaId = documentRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileKey,
                isCancelled = {
                    val active = sessionManager.getActiveSession()
                    val coroutineActive = callerContext[kotlinx.coroutines.Job]?.isCancelled != true
                    isCancelled() || !coroutineActive || active == null || active.sessionId != session.sessionId || active.isWiped
                }
            )
            val postActive = sessionManager.getActiveSession()
            require(postActive != null && postActive.sessionId == session.sessionId && !postActive.isWiped) {
                "Vault session changed."
            }
            written
        } finally {
            Arrays.fill(fileKey, 0.toByte())
        }
    }

    /**
     * Streams decrypted photo or video chunks directly into a user-selected `OutputStream`,
     * keeping only a single chunk in RAM and verifying active-session ownership.
     */
    suspend fun exportDecryptedMediaToStream(
        mediaRecord: MediaRecord,
        outputStream: OutputStream,
        expectedSessionId: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): Long = withContext(Dispatchers.IO) {
        val session = sessionManager.requireUnlockedSession()
        require(expectedSessionId == null || session.sessionId == expectedSessionId) { "Vault session changed." }
        val callerContext = currentCoroutineContext()
        val mediaEntity = dao.getMediaFileEntity(session.slotId, mediaRecord.id)
        val mediaFile = if (mediaEntity != null) {
            File(filesDir, mediaEntity.relativeMediaPath)
        } else {
            File(filesDir, "media/${mediaRecord.id}.pvmedia")
        }
        require(mediaFile.exists()) { "Encrypted media file not found on disk." }
        val fileKey = Base64.decode(mediaRecord.fileMediaKeyBase64)
        try {
            val written = StreamingMediaCryptoEngine.decryptMediaFileToStream(
                encryptedFile = mediaFile,
                outputStream = outputStream,
                mediaId = mediaRecord.id,
                vaultSlot = session.slotId,
                fileMediaKey = fileKey,
                isCancelled = {
                    val active = sessionManager.getActiveSession()
                    val coroutineActive = callerContext[kotlinx.coroutines.Job]?.isCancelled != true
                    isCancelled() || !coroutineActive || active == null || active.sessionId != session.sessionId || active.isWiped
                }
            )
            val postActive = sessionManager.getActiveSession()
            require(postActive != null && postActive.sessionId == session.sessionId && !postActive.isWiped) {
                "Vault session changed."
            }
            written
        } finally {
            Arrays.fill(fileKey, 0.toByte())
        }
    }

    /**
     * Exports an encrypted streaming backup bound to the currently unlocked vault session,
     * verifying authoritative database asset status/size/integrity and using the `PVAULTB3`
     * privacy-enhanced container by default.
     */
    suspend fun createAuthoritativeStreamingBackup(
        items: List<VaultItem>,
        backupPasswordChars: CharArray,
        outputStream: OutputStream,
        appVersionName: String = com.tpeditz.privatevault.v2.BuildConfig.VERSION_NAME.removeSuffix("-debug"),
        kdfParams: CryptoEngine.KdfParams = CryptoEngine.KdfParams(),
        isCancelled: () -> Boolean = { false },
        onProgress: (bytesWritten: Long, totalEstimatedBytes: Long) -> Unit = { _, _ -> },
        expectedSessionId: Long? = null,
        exportScope: BackupExportScope = BackupExportScope.ALL_DATA,
        useLegacyV2Container: Boolean = false
    ) = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val session = sessionManager.requireUnlockedSession()
            val initialSessionId = session.sessionId
            require(expectedSessionId == null || initialSessionId == expectedSessionId) { "Vault session changed." }
            val slotId = session.slotId
            require(!session.isWiped) { "Vault session is invalid or wiped." }

            val mediaEntities = dao.getAllMediaFileEntitiesForSlot(slotId).associateBy { it.mediaId }
            val docEntities = dao.getAllDocumentFileEntitiesForSlot(slotId).associateBy { it.documentId }

            val resolvedMap = HashMap<String, Pair<String?, String?>>(mediaEntities.size + docEntities.size)
            val expectations = HashMap<String, EncryptedBackupV2Engine.AuthoritativeAssetExpectation>(items.size)

            for (item in items) {
                if (item is MediaRecord) {
                    val m = mediaEntities[item.id]
                    if (m != null) {
                        require(m.importStatus == EncryptedMediaFileEntity.IMPORT_STATUS_COMMITTED) {
                            "Backup aborted: media asset ${item.title.ifBlank { item.id }} is not in committed state."
                        }
                        resolvedMap[item.id] = m.relativeMediaPath to m.relativeThumbPath
                        expectations[item.id] = EncryptedBackupV2Engine.AuthoritativeAssetExpectation(
                            relativeMediaOrDocPath = m.relativeMediaPath,
                            relativeThumbPath = m.relativeThumbPath,
                            expectedEncryptedBytes = m.encryptedSizeBytes,
                            expectedSha256Hex = m.ciphertextSha256,
                            expectedChunkCount = m.chunkCount,
                            verifyPvm1Integrity = true,
                            vaultSlotForAuth = slotId
                        )
                    } else {
                        expectations[item.id] = EncryptedBackupV2Engine.AuthoritativeAssetExpectation(
                            expectedEncryptedBytes = item.encryptedSizeBytes.takeIf { it > 0L },
                            expectedSha256Hex = item.ciphertextSha256Hex.takeIf { it.length == 64 },
                            expectedChunkCount = item.chunkCount.takeIf { it > 0 },
                            verifyPvm1Integrity = true,
                            vaultSlotForAuth = slotId
                        )
                    }
                } else if (item is DocumentRecord) {
                    val d = docEntities[item.id]
                    if (d != null) {
                        require(d.importStatus == EncryptedDocumentFileEntity.IMPORT_STATUS_COMMITTED) {
                            "Backup aborted: document asset ${item.title.ifBlank { item.id }} is not in committed state."
                        }
                        resolvedMap[item.id] = d.relativeFilePath to null
                        expectations[item.id] = EncryptedBackupV2Engine.AuthoritativeAssetExpectation(
                            relativeMediaOrDocPath = d.relativeFilePath,
                            relativeThumbPath = null,
                            expectedEncryptedBytes = d.encryptedSizeBytes,
                            expectedSha256Hex = d.ciphertextSha256,
                            expectedChunkCount = d.chunkCount,
                            verifyPvm1Integrity = true,
                            vaultSlotForAuth = slotId
                        )
                    } else {
                        expectations[item.id] = EncryptedBackupV2Engine.AuthoritativeAssetExpectation(
                            expectedEncryptedBytes = item.encryptedSizeBytes.takeIf { it > 0L },
                            expectedSha256Hex = item.ciphertextSha256Hex.takeIf { it.length == 64 },
                            expectedChunkCount = item.chunkCount.takeIf { it > 0 },
                            verifyPvm1Integrity = true,
                            vaultSlotForAuth = slotId
                        )
                    }
                }
            }

            val cancelledLambda = {
                val active = sessionManager.getActiveSession()
                isCancelled() || active == null || active.sessionId != initialSessionId || active.isWiped
            }

            if (useLegacyV2Container) {
                EncryptedBackupV2Engine.createStreamingBackup(
                    items = items,
                    backupPasswordChars = backupPasswordChars,
                    outputStream = outputStream,
                    appFilesDir = filesDir,
                    appVersionName = appVersionName,
                    kdfParams = kdfParams,
                    assetPathResolver = { id -> resolvedMap[id] ?: (null to null) },
                    isCancelled = cancelledLambda,
                    onProgress = onProgress,
                    assetExpectations = expectations,
                    exportScope = exportScope,
                    sourceVaultSlot = slotId
                )
            } else {
                EncryptedBackupV2Engine.createPrivacyEnhancedStreamingBackup(
                    items = items,
                    backupPasswordChars = backupPasswordChars,
                    outputStream = outputStream,
                    appFilesDir = filesDir,
                    appVersionName = appVersionName,
                    kdfParams = kdfParams,
                    assetPathResolver = { id -> resolvedMap[id] ?: (null to null) },
                    isCancelled = cancelledLambda,
                    onProgress = onProgress,
                    assetExpectations = expectations,
                    exportScope = exportScope,
                    sourceVaultSlot = slotId
                )
            }
        }
    }

    /**
     * Imports credentials from a user-supplied CSV file via Storage Access Framework, adhering strictly
     * to RFC 4180 parsing with exact credential preservation, resource-cap rejection instead of silent
     * truncation, session consistency, and atomic batch persistence.
     */
    suspend fun importCredentialsFromCsv(
        inputStream: InputStream,
        expectedSessionId: Long? = null
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            val session = sessionManager.requireUnlockedSession()
            val initialSessionId = session.sessionId
            require(expectedSessionId == null || initialSessionId == expectedSessionId) { "Vault session changed." }
            require(!session.isWiped) { "Vault session is invalid or wiped." }
            val targetSlot = session.slotId

            fun requireCsvSessionValid() {
                val active = sessionManager.getActiveSession()
                require(active != null && active.sessionId == initialSessionId && active.slotId == targetSlot && !active.isWiped) {
                    "Vault session changed or locked during CSV import."
                }
            }

            var importedCount = 0
            var skippedCount = 0
            val callerContext = currentCoroutineContext()

            val rows = BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
                parseRfc4180Csv(reader) {
                    callerContext.ensureActive()
                    requireCsvSessionValid()
                }
            }
            if (rows.isEmpty()) return@withLock Pair(0, 0)

            val headers = rows.first()
            var titleIdx = -1
            var userIdx = -1
            val passwordColumns = headers.indices.filter { index ->
                val key = headers[index].trim().removePrefix("\uFEFF").lowercase(Locale.US)
                key in setOf("password", "pass", "login_password", "login password", "passwd", "pwd") ||
                    key.endsWith("_pass") || key == "user_password"
            }
            require(passwordColumns.size <= 1) { "Multiple password columns. Keep only one password column." }
            val pwdIdx = passwordColumns.singleOrNull() ?: -1
            require(pwdIdx >= 0 || headers.none { it.contains("password", ignoreCase = true) }) {
                "Ambiguous password column. Rename the correct column to password."
            }
            var urlIdx = -1
            var notesIdx = -1
            var folderIdx = -1

            headers.forEachIndexed { index, rawHeader ->
                if (index == pwdIdx) return@forEachIndexed
                val h = rawHeader.trim().removePrefix("\uFEFF").lowercase(Locale.US)
                when {
                    h.contains("url") || h.contains("website") || h.contains("uri") || h == "origin" ->
                        if (urlIdx == -1) urlIdx = index
                    h.contains("username") || h.contains("email") || h.contains("user") || h == "login" || h.startsWith("login_user") ->
                        if (userIdx == -1) userIdx = index
                    h.contains("title") || h.contains("service") || h == "name" || h == "site_name" ->
                        if (titleIdx == -1) titleIdx = index
                    h.contains("note") || h.contains("comment") || h == "extra" ->
                        if (notesIdx == -1) notesIdx = index
                    h.contains("folder") || h.contains("category") || h == "grouping" ->
                        if (folderIdx == -1) folderIdx = index
                }
            }

            if (pwdIdx == -1 && userIdx == -1) {
                throw IllegalArgumentException("Unsupported CSV header: expected username or password columns.")
            }

            requireCsvSessionValid()
            val existingItems = getAllItemsForActiveSlot(initialSessionId)
            val folderIds = existingItems.filterIsInstance<VaultFolder>()
                .filter { it.scope == FolderScope.CREDENTIALS }
                .associate { it.name.lowercase(Locale.US) to it.id }.toMutableMap()
            val existingFingerprints = existingItems.filterIsInstance<CredentialRecord>()
                .filter { !it.isTrashed }
                .mapTo(HashSet()) { c ->
                    listOf(c.serviceName.lowercase(Locale.US), c.username, c.websiteUrl, c.password,
                        c.notes, c.folderName.lowercase(Locale.US))
                }

            val entitiesToInsert = ArrayList<EncryptedRecordEntity>(rows.size.coerceAtMost(256))
            val dek = session.borrowDekCopy()
            try {
                fun stage(item: VaultItem) {
                    val encoded = VaultRecordCodec.encode(item)
                    val nonce = CryptoEngine.generateNonce()
                    val aad = CryptoEngine.buildRecordAad(targetSlot, item.id)
                    val ciphertext = try {
                        CryptoEngine.encryptAesGcm(
                            keyBytes = dek,
                            nonce = nonce,
                            plaintext = encoded,
                            aad = aad
                        )
                    } finally {
                        Arrays.fill(encoded, 0.toByte())
                    }
                    entitiesToInsert.add(
                        EncryptedRecordEntity(
                            recordId = item.id,
                            vaultSlot = targetSlot,
                            schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                            nonce = nonce,
                            ciphertext = ciphertext
                        )
                    )
                }
                for (rowIndex in 1 until rows.size) {
                    callerContext.ensureActive()
                    requireCsvSessionValid()

                    val row = rows[rowIndex]
                    if (row.isEmpty() || row.all { it.isEmpty() }) continue

                    // Preserve exact credential values (quotes, spaces, multiline values, Unicode) with zero silent truncation.
                    val rawTitle = if (titleIdx in row.indices) row[titleIdx] else ""
                    val username = if (userIdx in row.indices) row[userIdx] else ""
                    val password = if (pwdIdx in row.indices) row[pwdIdx] else ""
                    val url = if (urlIdx in row.indices) row[urlIdx] else ""
                    val notes = if (notesIdx in row.indices) row[notesIdx] else ""
                    val folderName = if (folderIdx in row.indices) {
                        row[folderIdx].trim().ifBlank { VaultFolder.DEFAULT_FOLDER_NAME }
                    } else {
                        VaultFolder.DEFAULT_FOLDER_NAME
                    }

                    if (password.isEmpty() && username.isEmpty() && url.isBlank() && rawTitle.isBlank()) {
                        continue
                    }
                    if (password.isBlank() && username.isBlank()) {
                        skippedCount++
                        continue
                    }

                    val resolvedTitle = if (rawTitle.isBlank()) {
                        url.trim().removePrefix("https://").removePrefix("http://").substringBefore("/").ifBlank { "Credential" }
                    } else {
                        rawTitle
                    }
                    val folderKey = folderName.lowercase(Locale.US)
                    val fingerprint = listOf(resolvedTitle.lowercase(Locale.US), username, url, password, notes, folderKey)
                    if (!existingFingerprints.add(fingerprint)) {
                        skippedCount++
                        continue
                    }

                    val cred = CredentialRecord(
                        serviceName = resolvedTitle,
                        username = username,
                        password = password,
                        websiteUrl = url,
                        notes = notes,
                        folderName = folderName,
                        folderId = folderIds.getOrPut(folderKey) {
                            if (VaultFolder.isDefaultGeneralName(folderName)) VaultFolder.DEFAULT_CREDENTIAL_FOLDER_ID
                            else VaultFolder(name = folderName, scope = FolderScope.CREDENTIALS).also { stage(it) }.id
                        }
                    )
                    stage(cred)
                    importedCount++
                }

                callerContext.ensureActive()
                requireCsvSessionValid()
                if (entitiesToInsert.isNotEmpty()) {
                    runInTransaction {
                        callerContext.ensureActive()
                        requireCsvSessionValid()
                        dao.upsertRecords(entitiesToInsert)
                    }
                }
            } finally {
                Arrays.fill(dek, 0.toByte())
            }
            Pair(importedCount, skippedCount)
        }
    }

    private fun parseRfc4180Csv(
        reader: Reader,
        checkActive: () -> Unit = {}
    ): List<List<String>> {
        val maxCsvChars = 5 * 1024 * 1024
        val maxCsvRows = 10_000
        val maxFieldChars = 16_384
        var totalCharsRead = 0
        val records = mutableListOf<List<String>>()
        val currentRecord = mutableListOf<String>()
        val currentField = StringBuilder()
        var inQuotes = false

        fun appendChar(ch: Char) {
            if (currentField.length >= maxFieldChars) {
                throw IllegalArgumentException("CSV field exceeds maximum supported length ($maxFieldChars characters).")
            }
            currentField.append(ch)
        }

        fun commitRow() {
            if (records.size >= maxCsvRows) {
                throw IllegalArgumentException("CSV file exceeds maximum supported row limit ($maxCsvRows rows).")
            }
            records.add(currentRecord.toList())
            currentRecord.clear()
            checkActive()
        }

        while (true) {
            val ch = reader.read()
            if (ch == -1) break
            totalCharsRead++
            require(totalCharsRead <= maxCsvChars) { "CSV file exceeds maximum supported import size." }
            if ((totalCharsRead and 4095) == 0) {
                checkActive()
            }
            val c = ch.toChar()

            if (inQuotes) {
                if (c == '\"') {
                    reader.mark(1)
                    val nextCh = reader.read()
                    if (nextCh == '\"'.code) {
                        totalCharsRead++
                        require(totalCharsRead <= maxCsvChars) { "CSV file exceeds maximum supported import size." }
                        appendChar('\"')
                    } else {
                        inQuotes = false
                        if (nextCh != -1) reader.reset()
                    }
                } else {
                    appendChar(c)
                }
            } else {
                when (c) {
                    '\"' -> {
                        if (currentField.isEmpty()) {
                            inQuotes = true
                        } else {
                            appendChar(c)
                        }
                    }
                    ',' -> {
                        currentRecord.add(currentField.toString())
                        currentField.clear()
                    }
                    '\r' -> {
                        reader.mark(1)
                        val nextCh = reader.read()
                        if (nextCh != '\n'.code && nextCh != -1) {
                            reader.reset()
                        } else if (nextCh == '\n'.code) {
                            totalCharsRead++
                            require(totalCharsRead <= maxCsvChars) { "CSV file exceeds maximum supported import size." }
                        }
                        currentRecord.add(currentField.toString())
                        currentField.clear()
                        if (currentRecord.isNotEmpty()) {
                            commitRow()
                        }
                    }
                    '\n' -> {
                        currentRecord.add(currentField.toString())
                        currentField.clear()
                        if (currentRecord.isNotEmpty()) {
                            commitRow()
                        }
                    }
                    else -> {
                        appendChar(c)
                    }
                }
            }
        }

        if (inQuotes) {
            throw IllegalArgumentException("Malformed CSV file: unclosed quoted field.")
        }
        if (currentField.isNotEmpty() || currentRecord.isNotEmpty()) {
            currentRecord.add(currentField.toString())
            commitRow()
        }
        return records
    }

    data class RestoreReport(
        val restoredItemsCount: Int,
        val restoredMediaCount: Int,
        val restoredDocumentCount: Int
    )

    private suspend fun <T> runInTransaction(block: suspend () -> T): T {
        val db = database
        return when {
            db != null -> db.withTransaction { block() }
            dao is TransactionalVaultDao -> dao.withTransaction(block)
            else -> throw IllegalStateException("Restore requires an available database transaction.")
        }
    }

    private fun copyStreamWithSync(
        source: File,
        target: File,
        isCancelled: () -> Boolean = { false }
    ) {
        target.parentFile?.mkdirs()
        val buf = ByteArray(64 * 1024)
        try {
            source.inputStream().use { input ->
                FileOutputStream(target).use { fos ->
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        if (isCancelled()) throw CancellationException("Restore cancelled during file write.")
                        fos.write(buf, 0, read)
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }
        } catch (t: Throwable) {
            target.delete()
            throw t
        }
    }

    private fun computeFileSha256Hex(
        file: File,
        isCancelled: () -> Boolean = { false }
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { fis ->
            val buf = ByteArray(64 * 1024)
            var r: Int
            while (fis.read(buf).also { r = it } != -1) {
                if (isCancelled()) throw CancellationException("Restore cancelled during verification.")
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeRecoveryJournal(
        recoveryJournalDir: File,
        journalFile: File,
        slotId: Int,
        mode: RestoreMode,
        state: String,
        stagingDir: File? = null,
        writtenAssetFiles: List<File> = emptyList(),
        stagedFilesToPromote: List<Pair<File, File>> = emptyList(),
        filesToDeleteAfterCommit: List<File> = emptyList(),
        backedUpFiles: List<Pair<File, File>> = emptyList(),
        newlyCopiedFiles: List<File> = emptyList()
    ) {
        recoveryJournalDir.mkdirs()
        val json = JSONObject().apply {
            put("slotId", slotId)
            put("mode", mode.name)
            put("state", state)
            put("timestamp", System.currentTimeMillis())
            if (stagingDir != null) {
                put("stagingDir", stagingDir.absolutePath)
            }

            val writtenArr = JSONArray()
            for (f in writtenAssetFiles) {
                writtenArr.put(f.absolutePath)
            }
            put("writtenAssetFiles", writtenArr)

            val stagedArr = JSONArray()
            for ((staged, target) in stagedFilesToPromote) {
                stagedArr.put(JSONObject().apply {
                    put("staged", staged.absolutePath)
                    put("target", target.absolutePath)
                })
            }
            put("stagedFilesToPromote", stagedArr)

            val toDeleteArr = JSONArray()
            for (f in filesToDeleteAfterCommit) {
                toDeleteArr.put(f.absolutePath)
            }
            put("filesToDeleteAfterCommit", toDeleteArr)

            val backedUpArr = JSONArray()
            for ((orig, backup) in backedUpFiles) {
                backedUpArr.put(JSONObject().apply {
                    put("original", orig.absolutePath)
                    put("backup", backup.absolutePath)
                })
            }
            put("backedUpFiles", backedUpArr)

            val newlyCopiedArr = JSONArray()
            for (f in newlyCopiedFiles) {
                newlyCopiedArr.put(f.absolutePath)
            }
            put("newlyCopiedFiles", newlyCopiedArr)
        }

        val tempFile = File(recoveryJournalDir, "restore_manifest.tmp")
        FileOutputStream(tempFile).use { fos ->
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
        // Same-directory atomic replace (POSIX Os.rename on Android, NIO REPLACE_EXISTING on JVM).
        // Never fall back to a partial overwrite or remove the old journal before replacement completes.
        atomicReplaceFile(tempFile, journalFile)
        check(journalFile.exists()) { "Restore journal was not persisted safely." }
    }

    private fun atomicReplaceFile(sourceTemp: File, destination: File) {
        if (sourceTemp.renameTo(destination)) return
        val osRenamed = try {
            android.system.Os.rename(sourceTemp.absolutePath, destination.absolutePath)
            true
        } catch (_: Throwable) {
            false
        }
        if (osRenamed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            java.nio.file.Files.move(
                sourceTemp.toPath(),
                destination.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
            return
        }
        val nioMoved = runCatching {
            val filesCls = Class.forName("java.nio.file.Files")
            val pathCls = Class.forName("java.nio.file.Path")
            val copyOptCls = Class.forName("java.nio.file.CopyOption")
            val stdOptCls = Class.forName("java.nio.file.StandardCopyOption")
            val replaceExisting = java.lang.Enum.valueOf(stdOptCls.asSubclass(Enum::class.java), "REPLACE_EXISTING")
            val options = java.lang.reflect.Array.newInstance(copyOptCls, 1)
            java.lang.reflect.Array.set(options, 0, replaceExisting)
            val toPath = File::class.java.getMethod("toPath")
            val moveMethod = filesCls.getMethod("move", pathCls, pathCls, options.javaClass)
            moveMethod.invoke(null, toPath.invoke(sourceTemp), toPath.invoke(destination), options)
            true
        }.getOrDefault(false)
        if (!nioMoved) {
            throw java.io.IOException("Could not atomically replace restore journal.")
        }
    }

    /**
     * Authoritative startup recovery:
     * Queries the actual database (`dao.getAllMediaFileEntities()`, `dao.getAllDocumentFileEntities()`)
     * to distinguish committed assets from uncommitted/obsolete assets before deleting any files.
     * Never deletes any file currently referenced by any vault slot in the database.
     */
    fun recoverIncompleteRestoreIfPresent(): Boolean {
        val recoveryJournalDir = File(filesDir, RECOVERY_JOURNAL_DIR_NAME)
        if (!recoveryJournalDir.exists()) return false
        val journalFile = File(recoveryJournalDir, RECOVERY_MANIFEST_FILE_NAME)
        if (!journalFile.exists()) {
            recoveryJournalDir.deleteRecursively()
            return false
        }
        return executeRecoveryRollback(recoveryJournalDir, journalFile)
    }

    private fun getAuthoritativeReferencedCanonicalPaths(): Set<String> {
        return runBlocking(Dispatchers.IO) {
            val mediaPaths = dao.getAllMediaFileEntities().flatMap {
                listOf(File(filesDir, it.relativeMediaPath), File(filesDir, it.relativeThumbPath))
            }
            val docPaths = dao.getAllDocumentFileEntities().map {
                File(filesDir, it.relativeFilePath)
            }
            (mediaPaths + docPaths).mapNotNull { runCatching { it.canonicalPath }.getOrNull() }.toSet()
        }
    }

    private fun executeRecoveryRollback(recoveryJournalDir: File, journalFile: File): Boolean {
        var allCleanupSucceeded = true
        try {
            if (!journalFile.exists()) {
                recoveryJournalDir.deleteRecursively()
                return false
            }
            val json = JSONObject(journalFile.readText(StandardCharsets.UTF_8))
            val state = json.optString("state", STATE_PREPARING)
            val stagingDirStr = json.optString("stagingDir")
            val stagingDir = if (stagingDirStr.isNotBlank()) File(stagingDirStr) else null

            // CRITICAL: Authoritative database state must be readable before any cleanup.
            // If DB query fails, abort cleanup immediately without deleting any files or the journal.
            val authoritativeReferencedPaths = getAuthoritativeReferencedCanonicalPaths()

            // Handle unique durable writtenAssetFiles:
            // Any file written for a restore that is NOT referenced in the authoritative DB was uncommitted -> delete it.
            // Any file that IS referenced in the authoritative DB was committed -> NEVER delete it!
            val writtenArr = json.optJSONArray("writtenAssetFiles")
            if (writtenArr != null) {
                for (i in 0 until writtenArr.length()) {
                    val path = writtenArr.optString(i)
                    if (path.isNotBlank()) {
                        val f = File(path)
                        val canon = runCatching { f.canonicalPath }.getOrNull()
                        if (canon != null && !authoritativeReferencedPaths.contains(canon) && f.exists()) {
                            if (!f.delete()) allCleanupSucceeded = false
                        }
                    }
                }
            }

            if (state == STATE_COMMITTED) {
                // Backward compatibility: if an older staged recovery manifest was committed, promote remaining staged files
                val stagedArr = json.optJSONArray("stagedFilesToPromote")
                val promotedPaths = mutableSetOf<String>()
                if (stagedArr != null) {
                    for (i in 0 until stagedArr.length()) {
                        val pairObj = stagedArr.optJSONObject(i) ?: continue
                        val stagedFile = File(pairObj.getString("staged"))
                        val targetFile = File(pairObj.getString("target"))
                        if (stagedFile.exists()) {
                            targetFile.parentFile?.mkdirs()
                            stagedFile.copyTo(targetFile, overwrite = true)
                            if (!stagedFile.delete()) allCleanupSucceeded = false
                        }
                        if (targetFile.exists()) {
                            promotedPaths.add(targetFile.canonicalPath)
                        }
                    }
                }

                // Clean up obsolete replaced files only if they are NOT referenced by any DB entity or promoted path
                val toDeleteArr = json.optJSONArray("filesToDeleteAfterCommit")
                if (toDeleteArr != null) {
                    for (i in 0 until toDeleteArr.length()) {
                        val path = toDeleteArr.optString(i)
                        if (path.isNotBlank()) {
                            val f = File(path)
                            val canon = runCatching { f.canonicalPath }.getOrNull()
                            if (f.exists() && canon != null && !promotedPaths.contains(canon) && !authoritativeReferencedPaths.contains(canon)) {
                                if (!f.delete()) allCleanupSucceeded = false
                            }
                        }
                    }
                }
            } else {
                // Uncommitted restore: clean up temporary staging directory and legacy rollback buffers
                if (stagingDir != null && stagingDir.exists() && !stagingDir.deleteRecursively()) {
                    allCleanupSucceeded = false
                }

                val newlyCopiedArr = json.optJSONArray("newlyCopiedFiles")
                if (newlyCopiedArr != null) {
                    for (i in 0 until newlyCopiedArr.length()) {
                        val path = newlyCopiedArr.optString(i)
                        if (path.isNotBlank()) {
                            val f = File(path)
                            val canon = runCatching { f.canonicalPath }.getOrNull()
                            if (f.exists() && canon != null && !authoritativeReferencedPaths.contains(canon)) {
                                if (!f.delete()) allCleanupSucceeded = false
                            }
                        }
                    }
                }

                val backedUpArr = json.optJSONArray("backedUpFiles")
                if (backedUpArr != null) {
                    for (i in 0 until backedUpArr.length()) {
                        val pairObj = backedUpArr.optJSONObject(i) ?: continue
                        val origFile = File(pairObj.getString("original"))
                        val backupFile = File(pairObj.getString("backup"))
                        if (backupFile.exists()) {
                            origFile.parentFile?.mkdirs()
                            backupFile.copyTo(origFile, overwrite = true)
                            if (!backupFile.delete()) allCleanupSucceeded = false
                        }
                    }
                }
            }
            if (allCleanupSucceeded) {
                if (!recoveryJournalDir.deleteRecursively()) {
                    allCleanupSucceeded = false
                }
            }
            return allCleanupSucceeded
        } catch (e: Exception) {
            SafeVaultLogger.e("VaultRepo", "Recovery rollback execution aborted safely", e)
            return false
        }
    }

    private fun resolveStagedDocDir(stagingDir: File): File = sequenceOf(
        File(stagingDir, "documents"),
        File(stagingDir, "docs")
    ).firstOrNull { it.exists() } ?: File(stagingDir, "docs")

    private fun enforceRestoreModeScopePolicy(
        payload: BackupPayload,
        mode: RestoreMode,
        allowUnknownScopeReplace: Boolean
    ) {
        if (mode == RestoreMode.REPLACE_ACTIVE_VAULT) {
            if (payload.isPartialCategoryBackup) {
                throw IllegalArgumentException(
                    "Replace Active Vault is not allowed for partial category backups (${payload.scopeDisplayLabel}). Use Merge instead."
                )
            }
            if (!payload.isExportScopeKnown && !allowUnknownScopeReplace) {
                throw IllegalArgumentException(
                    "Backup scope is unknown. Confirm full replacement explicitly or use Merge to keep existing data."
                )
            }
        }
    }

    private fun collectPlannedDurableFiles(
        itemsToRestore: List<VaultItem>,
        commitToken: String,
        mediaDir: File,
        thumbDir: File,
        docDir: File
    ): MutableList<File> {
        val written = mutableListOf<File>()
        for (item in itemsToRestore) {
            if (item is MediaRecord) {
                written.add(VaultFileSafety.requireWithin(mediaDir, File(mediaDir, "${item.id}_$commitToken.pvmedia")))
                written.add(VaultFileSafety.requireWithin(thumbDir, File(thumbDir, "${item.id}_$commitToken.pvthumb")))
            } else if (item is DocumentRecord) {
                written.add(VaultFileSafety.requireWithin(docDir, File(docDir, "${item.id}_$commitToken.pvdoc")))
            }
        }
        return written
    }

    private data class ValidatedStagedAssetPlan(
        val sourceSlotsByAssetId: Map<String, Int>
    )

    private class ThumbnailAuthException(
        message: String,
        cause: Throwable
    ) : IllegalArgumentException(message, cause)

    private fun copyDurableRestoreAssets(
        itemsToRestore: List<VaultItem>,
        destSlotId: Int,
        sourceSlotsByAssetId: Map<String, Int>,
        commitToken: String,
        mediaDir: File,
        thumbDir: File,
        docDir: File,
        stagedMediaDir: File,
        stagedThumbDir: File,
        stagedDocDir: File,
        durableMediaRelPaths: MutableMap<String, Pair<String, String>>,
        durableDocRelPaths: MutableMap<String, String>,
        isCancelled: () -> Boolean
    ): List<VaultItem> {
        val preparedItems = ArrayList<VaultItem>(itemsToRestore.size)
        for (item in itemsToRestore) {
            if (isCancelled()) throw CancellationException("Restore cancelled during file write.")
            when (item) {
                is MediaRecord -> {
                    val stagedMediaFile = sequenceOf(
                        File(stagedMediaDir, "${item.id}.pvmedia"),
                        File(stagedMediaDir, "${item.id}.pvm")
                    ).first { it.exists() }
                    val stagedThumbFile = sequenceOf(
                        File(stagedThumbDir, "${item.id}.pvthumb"),
                        File(stagedThumbDir, "${item.id}.pvt")
                    ).first { it.exists() }
                    val relMediaPath = "media/${item.id}_$commitToken.pvmedia"
                    val relThumbPath = "thumbs/${item.id}_$commitToken.pvthumb"
                    val destMediaFile = File(filesDir, relMediaPath)
                    val destThumbFile = File(filesDir, relThumbPath)
                    VaultFileSafety.requireWithin(mediaDir, destMediaFile)
                    VaultFileSafety.requireWithin(thumbDir, destThumbFile)

                    val sourceSlot = sourceSlotsByAssetId[item.id] ?: destSlotId
                    val finalItem = if (sourceSlot == destSlotId) {
                        copyStreamWithSync(stagedMediaFile, destMediaFile, isCancelled)
                        copyStreamWithSync(stagedThumbFile, destThumbFile, isCancelled)
                        item
                    } else {
                        val mediaKey = Base64.decode(item.fileMediaKeyBase64)
                        val thumbKey = Base64.decode(item.thumbnailKeyBase64)
                        try {
                            StreamingMediaCryptoEngine.rebindEncryptedMediaFileSlot(
                                sourceFile = stagedMediaFile,
                                targetFile = destMediaFile,
                                mediaId = item.id,
                                sourceVaultSlot = sourceSlot,
                                destVaultSlot = destSlotId,
                                fileMediaKey = mediaKey,
                                isCancelled = isCancelled
                            )
                            StreamingMediaCryptoEngine.rebindEncryptedThumbnailFileSlot(
                                sourceThumbFile = stagedThumbFile,
                                targetThumbFile = destThumbFile,
                                mediaId = item.id,
                                sourceVaultSlot = sourceSlot,
                                destVaultSlot = destSlotId,
                                thumbKey = thumbKey,
                                isCancelled = isCancelled
                            )
                            val verifiedMedia = StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                                encryptedFile = destMediaFile,
                                mediaId = item.id,
                                vaultSlot = destSlotId,
                                fileMediaKey = mediaKey,
                                isCancelled = isCancelled
                            )
                            StreamingMediaCryptoEngine.verifyEncryptedThumbnailFile(
                                thumbFile = destThumbFile,
                                mediaId = item.id,
                                vaultSlot = destSlotId,
                                thumbKey = thumbKey,
                                isCancelled = isCancelled
                            )
                            item.copy(
                                encryptedSizeBytes = verifiedMedia.encryptedFileBytes,
                                chunkCount = verifiedMedia.header.totalChunks,
                                formatVersion = verifiedMedia.header.formatVersion,
                                ciphertextSha256Hex = verifiedMedia.ciphertextSha256Hex
                            )
                        } finally {
                            Arrays.fill(mediaKey, 0.toByte())
                            Arrays.fill(thumbKey, 0.toByte())
                        }
                    }
                    durableMediaRelPaths[item.id] = relMediaPath to relThumbPath
                    preparedItems.add(finalItem)
                }

                is DocumentRecord -> {
                    val stagedDocFile = sequenceOf(
                        File(stagedDocDir, "${item.id}.pvdoc"),
                        File(stagedDocDir, "${item.id}.pvm")
                    ).first { it.exists() }
                    val relDocPath = "documents/${item.id}_$commitToken.pvdoc"
                    val destDocFile = File(filesDir, relDocPath)
                    VaultFileSafety.requireWithin(docDir, destDocFile)

                    val sourceSlot = sourceSlotsByAssetId[item.id] ?: destSlotId
                    val finalItem = if (sourceSlot == destSlotId) {
                        copyStreamWithSync(stagedDocFile, destDocFile, isCancelled)
                        item
                    } else {
                        val docKey = Base64.decode(item.fileKeyBase64)
                        try {
                            StreamingMediaCryptoEngine.rebindEncryptedMediaFileSlot(
                                sourceFile = stagedDocFile,
                                targetFile = destDocFile,
                                mediaId = item.id,
                                sourceVaultSlot = sourceSlot,
                                destVaultSlot = destSlotId,
                                fileMediaKey = docKey,
                                isCancelled = isCancelled
                            )
                            val verifiedDoc = StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                                encryptedFile = destDocFile,
                                mediaId = item.id,
                                vaultSlot = destSlotId,
                                fileMediaKey = docKey,
                                isCancelled = isCancelled
                            )
                            item.copy(
                                encryptedSizeBytes = verifiedDoc.encryptedFileBytes,
                                chunkCount = verifiedDoc.header.totalChunks,
                                formatVersion = verifiedDoc.header.formatVersion,
                                ciphertextSha256Hex = verifiedDoc.ciphertextSha256Hex
                            )
                        } finally {
                            Arrays.fill(docKey, 0.toByte())
                        }
                    }
                    durableDocRelPaths[item.id] = relDocPath
                    preparedItems.add(finalItem)
                }

                else -> {
                    preparedItems.add(item)
                }
            }
        }
        return preparedItems
    }

    private suspend fun persistRestoredItemsInTransaction(
        slotId: Int,
        dek: ByteArray,
        itemsToRestore: List<VaultItem>,
        durableMediaRelPaths: Map<String, Pair<String, String>>,
        durableDocRelPaths: Map<String, String>
    ): RestoreReport {
        var restoredItems = 0
        var restoredMedia = 0
        var restoredDocs = 0
        for (item in itemsToRestore) {
            val rawBytes = VaultRecordCodec.encode(item)
            val nonce = CryptoEngine.generateNonce()
            val aad = CryptoEngine.buildRecordAad(vaultSlot = slotId, recordId = item.id, schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION)
            val ciphertext = CryptoEngine.encryptAesGcm(dek, nonce, rawBytes, aad)
            val recordEntity = EncryptedRecordEntity(
                recordId = item.id,
                vaultSlot = slotId,
                schemaVersion = CryptoEngine.RECORD_SCHEMA_VERSION,
                nonce = nonce,
                ciphertext = ciphertext
            )
            dao.upsertRecord(recordEntity)
            restoredItems++

            if (item is MediaRecord) {
                val (relMedia, relThumb) = durableMediaRelPaths.getValue(item.id)
                val mediaFile = File(filesDir, relMedia)
                dao.upsertMediaFileEntity(
                    EncryptedMediaFileEntity(
                        vaultSlot = slotId,
                        mediaId = item.id,
                        formatVersion = item.formatVersion,
                        relativeMediaPath = relMedia,
                        relativeThumbPath = relThumb,
                        encryptedSizeBytes = mediaFile.length(),
                        chunkCount = item.chunkCount,
                        ciphertextSha256 = item.ciphertextSha256Hex,
                        importStatus = EncryptedMediaFileEntity.IMPORT_STATUS_COMMITTED,
                        createdAtEpochMs = item.createdAtEpochMs
                    )
                )
                restoredMedia++
            }

            if (item is DocumentRecord) {
                val relDoc = durableDocRelPaths.getValue(item.id)
                val docFile = File(filesDir, relDoc)
                dao.upsertDocumentFileEntity(
                    EncryptedDocumentFileEntity(
                        vaultSlot = slotId,
                        documentId = item.id,
                        formatVersion = item.formatVersion,
                        relativeFilePath = relDoc,
                        encryptedSizeBytes = docFile.length(),
                        chunkCount = item.chunkCount,
                        ciphertextSha256 = item.ciphertextSha256Hex,
                        importStatus = EncryptedDocumentFileEntity.IMPORT_STATUS_COMMITTED,
                        createdAtEpochMs = item.createdAtEpochMs
                    )
                )
                restoredDocs++
            }
        }
        return RestoreReport(restoredItems, restoredMedia, restoredDocs)
    }

    /**
     * Validates all staged records, keys, SHA-256 digests, and `PVM1`/thumbnail AEAD payloads
     * for `slotId` (using recorded source slot or backward-compatible slot fallback for older
     * backups) without requiring an unlocked vault or mutating any vault state.
     */
    suspend fun validateStagedAssetsForSlot(
        staged: StagedBackupRestore,
        slotId: Int,
        isCancelled: () -> Boolean = { false }
    ) {
        validateAndPlanStagedAssetsForSlot(staged, slotId, isCancelled)
    }

    private suspend fun validateAndPlanStagedAssetsForSlot(
        staged: StagedBackupRestore,
        destSlotId: Int,
        isCancelled: () -> Boolean = { false }
    ): ValidatedStagedAssetPlan = withContext(Dispatchers.IO) {
        require(destSlotId == VaultSessionManager.REAL_SLOT || destSlotId == VaultSessionManager.DECOY_SLOT) {
            "Restore rejected: Invalid destination vault slot ($destSlotId)."
        }
        staged.payload.sourceVaultSlot?.let {
            require(it == VaultSessionManager.REAL_SLOT || it == VaultSessionManager.DECOY_SLOT) {
                "Restore rejected: Invalid source vault slot ($it) in backup."
            }
        }
        val alternateSlot = if (destSlotId == VaultSessionManager.REAL_SLOT) {
            VaultSessionManager.DECOY_SLOT
        } else {
            VaultSessionManager.REAL_SLOT
        }

        val stagedMediaDir = File(staged.stagingDir, "media")
        val stagedThumbDir = File(staged.stagingDir, "thumbs")
        val stagedDocDir = resolveStagedDocDir(staged.stagingDir)
        val pvm1Magic = "PVM1".toByteArray(StandardCharsets.US_ASCII)

        val sourceSlotsByAssetId = HashMap<String, Int>()
        val seenIds = HashSet<String>(staged.payload.items.size)
        for (item in staged.payload.items) {
            if (isCancelled()) throw CancellationException("Restore cancelled during validation.")
            require(item.id.isNotBlank()) { "Restore rejected: Encountered record with blank ID." }
            if (item is MediaRecord || item is DocumentRecord) VaultFileSafety.requireAssetId(item.id)
            require(seenIds.add(item.id)) { "Restore rejected: Duplicate record ID ${item.id} in backup manifest." }

            if (item is MediaRecord) {
                val stagedMediaFile = sequenceOf(
                    File(stagedMediaDir, "${item.id}.pvmedia"),
                    File(stagedMediaDir, "${item.id}.pvm")
                ).firstOrNull { it.exists() }
                    ?: throw IllegalArgumentException("Restore rejected: Missing media payload file for record ${item.id} (${item.title}).")
                require(stagedMediaFile.length() > 0L) {
                    "Restore rejected: Empty media payload file for ${item.id}."
                }
                require(item.fileMediaKeyBase64.isNotBlank() && item.thumbnailKeyBase64.isNotBlank()) {
                    "Restore rejected: Missing authentic encryption keys for media ${item.id}."
                }
                val mediaKey = runCatching { Base64.decode(item.fileMediaKeyBase64) }.getOrNull()
                require(mediaKey != null && mediaKey.size == 32) {
                    "Restore rejected: Invalid 256-bit media encryption key for ${item.id}."
                }
                val thumbKey = runCatching { Base64.decode(item.thumbnailKeyBase64) }.getOrNull()
                require(thumbKey != null && thumbKey.size == 32) {
                    "Restore rejected: Invalid 256-bit thumbnail encryption key for ${item.id}."
                }
                try {
                    if (item.ciphertextSha256Hex.length == 64) {
                        val computedSha = computeFileSha256Hex(stagedMediaFile, isCancelled)
                        require(computedSha.equals(item.ciphertextSha256Hex, ignoreCase = true)) {
                            "Restore rejected: SHA-256 digest mismatch on media payload for ${item.id}."
                        }
                    }
                    val headerBytes = ByteArray(4)
                    stagedMediaFile.inputStream().use { it.read(headerBytes) }
                    require(headerBytes.contentEquals(pvm1Magic)) {
                        "Restore rejected: Media payload for ${item.id} lacks valid PVM1 encrypted header."
                    }

                    val stagedThumbFile = sequenceOf(
                        File(stagedThumbDir, "${item.id}.pvthumb"),
                        File(stagedThumbDir, "${item.id}.pvt")
                    ).firstOrNull { it.exists() }
                    require(stagedThumbFile != null && stagedThumbFile.exists() && stagedThumbFile.length() > 0L) {
                        "Restore rejected: Missing thumbnail payload file for ${item.id}."
                    }

                    val candidateSlots = resolveCandidateSourceSlots(
                        staged = staged,
                        assetId = item.id,
                        assetLabel = "media",
                        destSlotId = destSlotId,
                        alternateSlot = alternateSlot
                    )

                    var authenticatedSlot: Int? = null
                    var lastAuthError: Throwable? = null
                    for (candidateSlot in candidateSlots) {
                        try {
                            StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                                encryptedFile = stagedMediaFile,
                                mediaId = item.id,
                                vaultSlot = candidateSlot,
                                fileMediaKey = mediaKey,
                                isCancelled = isCancelled
                            )
                            try {
                                StreamingMediaCryptoEngine.verifyEncryptedThumbnailFile(
                                    thumbFile = stagedThumbFile,
                                    mediaId = item.id,
                                    vaultSlot = candidateSlot,
                                    thumbKey = thumbKey,
                                    isCancelled = isCancelled
                                )
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                throw ThumbnailAuthException(
                                    "Restore rejected: Thumbnail authentication failed for ${item.id}: ${t.message}",
                                    t
                                )
                            }
                            authenticatedSlot = candidateSlot
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: AEADBadTagException) {
                            if (lastAuthError !is ThumbnailAuthException) {
                                lastAuthError = e
                            }
                        } catch (e: ThumbnailAuthException) {
                            if (e.cause is AEADBadTagException) {
                                lastAuthError = e
                            } else {
                                throw IllegalArgumentException(e.message, e.cause)
                            }
                        }
                    }
                    if (authenticatedSlot == null) {
                        val err = lastAuthError
                        if (err is ThumbnailAuthException) {
                            throw IllegalArgumentException(err.message, err.cause)
                        }
                        throw (err ?: IllegalArgumentException("Restore rejected: Media authentication failed for ${item.id}."))
                    }
                    sourceSlotsByAssetId[item.id] = authenticatedSlot
                } finally {
                    Arrays.fill(mediaKey, 0.toByte())
                    Arrays.fill(thumbKey, 0.toByte())
                }
            }

            if (item is DocumentRecord) {
                val stagedDocFile = sequenceOf(
                    File(stagedDocDir, "${item.id}.pvdoc"),
                    File(stagedDocDir, "${item.id}.pvm")
                ).firstOrNull { it.exists() }
                    ?: throw IllegalArgumentException("Restore rejected: Missing document payload file for record ${item.id} (${item.title}).")
                require(stagedDocFile.length() > 0L) {
                    "Restore rejected: Empty document payload file for ${item.id}."
                }
                require(item.fileKeyBase64.isNotBlank()) {
                    "Restore rejected: Missing authentic encryption key for document ${item.id}."
                }
                val docKey = runCatching { Base64.decode(item.fileKeyBase64) }.getOrNull()
                require(docKey != null && docKey.size == 32) {
                    "Restore rejected: Invalid 256-bit document encryption key for ${item.id}."
                }
                try {
                    if (item.ciphertextSha256Hex.length == 64) {
                        val computedSha = computeFileSha256Hex(stagedDocFile, isCancelled)
                        require(computedSha.equals(item.ciphertextSha256Hex, ignoreCase = true)) {
                            "Restore rejected: SHA-256 digest mismatch on document payload for ${item.id}."
                        }
                    }
                    val docHeader = ByteArray(4)
                    stagedDocFile.inputStream().use { it.read(docHeader) }
                    require(docHeader.contentEquals(pvm1Magic)) {
                        "Restore rejected: Document payload for ${item.id} lacks valid PVM1 encrypted header."
                    }

                    val candidateSlots = resolveCandidateSourceSlots(
                        staged = staged,
                        assetId = item.id,
                        assetLabel = "document",
                        destSlotId = destSlotId,
                        alternateSlot = alternateSlot
                    )

                    var authenticatedSlot: Int? = null
                    var lastAuthError: AEADBadTagException? = null
                    for (candidateSlot in candidateSlots) {
                        try {
                            StreamingMediaCryptoEngine.verifyEncryptedMediaFileEveryChunk(
                                encryptedFile = stagedDocFile,
                                mediaId = item.id,
                                vaultSlot = candidateSlot,
                                fileMediaKey = docKey,
                                isCancelled = isCancelled
                            )
                            authenticatedSlot = candidateSlot
                            break
                        } catch (e: AEADBadTagException) {
                            lastAuthError = e
                        }
                    }
                    if (authenticatedSlot == null) {
                        throw (lastAuthError ?: IllegalArgumentException("Restore rejected: Document authentication failed for ${item.id}."))
                    }
                    sourceSlotsByAssetId[item.id] = authenticatedSlot
                } finally {
                    Arrays.fill(docKey, 0.toByte())
                }
            }
        }
        ValidatedStagedAssetPlan(sourceSlotsByAssetId = sourceSlotsByAssetId)
    }

    private fun resolveCandidateSourceSlots(
        staged: StagedBackupRestore,
        assetId: String,
        assetLabel: String,
        destSlotId: Int,
        alternateSlot: Int
    ): List<Int> {
        val declaredSlot = staged.payload.resolvedSourceSlotForAsset(assetId) ?: return listOf(destSlotId, alternateSlot)
        require(declaredSlot == VaultSessionManager.REAL_SLOT || declaredSlot == VaultSessionManager.DECOY_SLOT) {
            "Restore rejected: Invalid source slot ($declaredSlot) for $assetLabel $assetId."
        }
        return listOf(declaredSlot)
    }

    suspend fun commitRestore(
        staged: StagedBackupRestore,
        mode: RestoreMode,
        isCancelled: () -> Boolean = { false },
        allowUnknownScopeReplace: Boolean = true
    ): RestoreReport = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            if (isCancelled()) throw CancellationException("Restore cancelled before execution.")
            enforceRestoreModeScopePolicy(staged.payload, mode, allowUnknownScopeReplace)

            val session = sessionManager.requireUnlockedSession()
            val initialSessionId = session.sessionId
            val slotId = session.slotId
            require(!session.isWiped) { "Vault operation rejected: Vault session is wiped or invalid." }

            val mediaDir = File(filesDir, "media").apply { mkdirs() }
            val thumbDir = File(filesDir, "thumbs").apply { mkdirs() }
            val docDir = File(filesDir, "documents").apply { mkdirs() }

            val stagedMediaDir = File(staged.stagingDir, "media")
            val stagedThumbDir = File(staged.stagingDir, "thumbs")
            val stagedDocDir = resolveStagedDocDir(staged.stagingDir)

            // 1. Strict Upfront Pre-flight Validation & Authentication of All Payloads and Keys
            val assetPlan = validateAndPlanStagedAssetsForSlot(staged, slotId, isCancelled)

            // 2. Write Validated Restored Files to Unique Durable App-Private Paths BEFORE Database Commit.
            val commitToken = UUID.randomUUID().toString().replace("-", "").take(12)
            val recoveryJournalDir = File(filesDir, RECOVERY_JOURNAL_DIR_NAME)
            val journalFile = File(recoveryJournalDir, RECOVERY_MANIFEST_FILE_NAME)
            if (journalFile.exists()) {
                check(executeRecoveryRollback(recoveryJournalDir, journalFile)) { "Previous restore recovery is still pending." }
            }

            var journalWritten = false
            val durableMediaRelPaths = mutableMapOf<String, Pair<String, String>>()
            val durableDocRelPaths = mutableMapOf<String, String>()

            val dek = session.borrowDekCopy()
            try {
                val existingRecordsMap = if (mode == RestoreMode.MERGE_KEEP_NEWEST) {
                    dao.getRecordsForSlot(slotId).associateBy { it.recordId }
                } else {
                    emptyMap()
                }

                val itemsToRestore = mutableListOf<VaultItem>()
                for (item in staged.payload.items) {
                    if (mode == RestoreMode.MERGE_KEEP_NEWEST && existingRecordsMap.containsKey(item.id)) {
                        val existingEntity = existingRecordsMap[item.id]
                        if (existingEntity != null) {
                            val existingDecrypted = runCatching {
                                val itemBytes = CryptoEngine.decryptAesGcm(
                                    keyBytes = dek,
                                    nonce = existingEntity.nonce,
                                    ciphertext = existingEntity.ciphertext,
                                    aad = CryptoEngine.buildRecordAad(vaultSlot = slotId, recordId = item.id, schemaVersion = existingEntity.schemaVersion)
                                )
                                VaultRecordCodec.decode(itemBytes)
                            }.getOrNull()
                            if (existingDecrypted != null && existingDecrypted.updatedAtEpochMs >= item.updatedAtEpochMs) {
                                continue
                            }
                        }
                    }
                    itemsToRestore.add(item)
                }

                val filesToDeleteAfterCommit = mutableListOf<File>()
                if (mode == RestoreMode.REPLACE_ACTIVE_VAULT) {
                    val existingMedia = dao.getAllMediaFileEntitiesForSlot(slotId)
                    val existingDocs = dao.getAllDocumentFileEntitiesForSlot(slotId)
                    for (m in existingMedia) {
                        filesToDeleteAfterCommit.add(File(filesDir, m.relativeMediaPath))
                        filesToDeleteAfterCommit.add(File(filesDir, m.relativeThumbPath))
                    }
                    for (d in existingDocs) {
                        filesToDeleteAfterCommit.add(File(filesDir, d.relativeFilePath))
                    }
                } else if (mode == RestoreMode.MERGE_KEEP_NEWEST) {
                    for (item in itemsToRestore) {
                        if (item is MediaRecord) {
                            dao.getMediaFileEntity(slotId, item.id)?.let { old ->
                                filesToDeleteAfterCommit.add(File(filesDir, old.relativeMediaPath))
                                filesToDeleteAfterCommit.add(File(filesDir, old.relativeThumbPath))
                            }
                        } else if (item is DocumentRecord) {
                            dao.getDocumentFileEntity(slotId, item.id)?.let { old ->
                                filesToDeleteAfterCommit.add(File(filesDir, old.relativeFilePath))
                            }
                        }
                    }
                }

                val writtenDurableFiles = collectPlannedDurableFiles(
                    itemsToRestore = itemsToRestore,
                    commitToken = commitToken,
                    mediaDir = mediaDir,
                    thumbDir = thumbDir,
                    docDir = docDir
                )
                writeRecoveryJournal(
                    recoveryJournalDir = recoveryJournalDir,
                    journalFile = journalFile,
                    slotId = slotId,
                    mode = mode,
                    state = STATE_PREPARING,
                    stagingDir = staged.stagingDir,
                    writtenAssetFiles = writtenDurableFiles,
                    filesToDeleteAfterCommit = filesToDeleteAfterCommit
                )
                journalWritten = true

                val preparedRestoreItems = copyDurableRestoreAssets(
                    itemsToRestore = itemsToRestore,
                    destSlotId = slotId,
                    sourceSlotsByAssetId = assetPlan.sourceSlotsByAssetId,
                    commitToken = commitToken,
                    mediaDir = mediaDir,
                    thumbDir = thumbDir,
                    docDir = docDir,
                    stagedMediaDir = stagedMediaDir,
                    stagedThumbDir = stagedThumbDir,
                    stagedDocDir = stagedDocDir,
                    durableMediaRelPaths = durableMediaRelPaths,
                    durableDocRelPaths = durableDocRelPaths,
                    isCancelled = isCancelled
                )

                writeRecoveryJournal(
                    recoveryJournalDir = recoveryJournalDir,
                    journalFile = journalFile,
                    slotId = slotId,
                    mode = mode,
                    state = STATE_STAGED,
                    stagingDir = staged.stagingDir,
                    writtenAssetFiles = writtenDurableFiles,
                    filesToDeleteAfterCommit = filesToDeleteAfterCommit
                )

                if (isCancelled()) throw CancellationException("Restore cancelled before database commit.")

                val preDbSession = sessionManager.requireUnlockedSession()
                require(preDbSession.sessionId == initialSessionId && preDbSession.slotId == slotId && !preDbSession.isWiped) {
                    "Vault operation rejected: Session changed or was locked before database commit."
                }

                var report = RestoreReport(0, 0, 0)
                var dbCommitted = false

                // 3. Atomically Commit Records and References to Already-Completed Durable Files
                try {
                    runInTransaction {
                        val activeSession = sessionManager.requireUnlockedSession()
                        require(activeSession.sessionId == initialSessionId && activeSession.slotId == slotId && !activeSession.isWiped) {
                            "Vault session invalidated during database transaction."
                        }

                        if (mode == RestoreMode.REPLACE_ACTIVE_VAULT) {
                            dao.deleteAllRecordsForSlot(slotId)
                            dao.deleteAllMediaFilesForSlot(slotId)
                            dao.deleteAllDocumentFilesForSlot(slotId)
                        }

                        report = persistRestoredItemsInTransaction(
                            slotId = slotId,
                            dek = dek,
                            itemsToRestore = preparedRestoreItems,
                            durableMediaRelPaths = durableMediaRelPaths,
                            durableDocRelPaths = durableDocRelPaths
                        )
                    }
                    dbCommitted = true

                    // 4. Transition journal to STATE_COMMITTED, then clean obsolete unreferenced files cleanly
                    runCatching {
                        writeRecoveryJournal(
                            recoveryJournalDir = recoveryJournalDir,
                            journalFile = journalFile,
                            slotId = slotId,
                            mode = mode,
                            state = STATE_COMMITTED,
                            stagingDir = staged.stagingDir,
                            writtenAssetFiles = writtenDurableFiles,
                            filesToDeleteAfterCommit = filesToDeleteAfterCommit
                        )
                    }

                    val postCommitClean = runCatching {
                        val authoritativePaths = getAuthoritativeReferencedCanonicalPaths()
                        var allDeleted = true
                        for (f in filesToDeleteAfterCommit) {
                            val canon = runCatching { f.canonicalPath }.getOrNull()
                            if (f.exists() && canon != null && !authoritativePaths.contains(canon)) {
                                if (!f.delete()) allDeleted = false
                            }
                        }
                        if (allDeleted) {
                            recoveryJournalDir.deleteRecursively()
                        }
                        allDeleted
                    }.getOrDefault(false)
                    if (!postCommitClean) {
                        SafeVaultLogger.w("VaultRepo", "Post-commit obsolete file cleanup deferred to next recovery pass")
                    }
                    runCatching { staged.stagingDir.deleteRecursively() }

                    report
                } catch (e: Exception) {
                    if (!dbCommitted) {
                        executeRecoveryRollback(recoveryJournalDir, journalFile)
                        throw e
                    }
                    report
                }
            } catch (e: Exception) {
                if (journalWritten && journalFile.exists()) {
                    executeRecoveryRollback(recoveryJournalDir, journalFile)
                }
                SafeVaultLogger.e("VaultRepo", "Restore aborted before commit", e)
                throw e
            } finally {
                Arrays.fill(dek, 0.toByte())
            }
        }
    }

    suspend fun changeMasterPassword(
        currentPasswordChars: CharArray,
        newPasswordChars: CharArray,
        expectedSessionId: Long? = null
    ): Boolean = withContext(Dispatchers.IO) {
        vaultMutationMutex.withLock {
            kdfMutex.withLock {
                val policy = PasswordPolicy.validateNewPassword(newPasswordChars, "Vault password")
                require(policy.isValid) { policy.errorMessage ?: "Invalid new password." }
                val session = sessionManager.requireUnlockedSession()
                if (expectedSessionId != null) {
                    require(session.sessionId == expectedSessionId) { "Vault session changed." }
                }
                val activeSessionId = session.sessionId
                val targetSlot = session.slotId

        val envelope = dao.getEnvelopeForSlot(targetSlot)
            ?: throw IllegalStateException("Envelope not found.")

        val unwrappedPayload = unwrapEnvelopeWithLegacyFallback(currentPasswordChars, envelope)
        if (unwrappedPayload == null || !unwrappedPayload.isActiveVault) {
            unwrappedPayload?.wipe()
            return@withContext false
        }

        // Prevent password collisions with the opposite active vault in either direction.
        val oppositeSlot = if (targetSlot == VaultSessionManager.REAL_SLOT) {
            VaultSessionManager.DECOY_SLOT
        } else {
            VaultSessionManager.REAL_SLOT
        }
        val oppositeEnvelope = dao.getEnvelopeForSlot(oppositeSlot)
        if (oppositeEnvelope != null) {
            val oppositePayload = unwrapEnvelopeWithLegacyFallback(newPasswordChars, oppositeEnvelope)
            if (oppositePayload != null) {
                val isOppositeActive = oppositePayload.isActiveVault
                oppositePayload.wipe()
                if (isOppositeActive) {
                    unwrappedPayload.wipe()
                    throw IllegalArgumentException("Choose a different vault password.")
                }
            }
        }

        var newKek: ByteArray? = null
        try {
            val newSalt = CryptoEngine.generateSalt()
            val newNonce = CryptoEngine.generateNonce()
            val newKdfParams = CryptoEngine.KdfParams()
            newKek = CryptoEngine.deriveKeyArgon2id(
                passwordChars = newPasswordChars,
                salt = newSalt,
                params = newKdfParams,
                normalizeUnicodeNfc = true
            )
            val updatedPayload = unwrappedPayload.copy(
                rotatedAtEpochMs = System.currentTimeMillis()
            )
            val newWrappedCiphertext = CryptoEngine.wrapEnvelopePayload(
                kekBytes = newKek,
                nonce = newNonce,
                slotId = targetSlot,
                envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                params = newKdfParams,
                payload = updatedPayload
            )
            Arrays.fill(newKek, 0.toByte())
            newKek = null

            require(sessionManager.requireUnlockedSession().sessionId == activeSessionId) { "Vault session changed." }
            val updatedEnvelope = envelope.copy(
                envelopeVersion = CryptoEngine.ENVELOPE_VERSION,
                kdfAlgorithm = CryptoEngine.KDF_ALGORITHM_ARGON2ID,
                kdfMemoryKb = newKdfParams.memoryKb,
                kdfIterations = newKdfParams.iterations,
                kdfParallelism = newKdfParams.parallelism,
                kdfSalt = newSalt,
                envelopeNonce = newNonce,
                wrappedPayloadCiphertext = newWrappedCiphertext,
                biometricNonce = null,
                biometricWrappedDek = null
            )
            dao.upsertEnvelope(updatedEnvelope)
            if (targetSlot == VaultSessionManager.REAL_SLOT) {
                BiometricKeystoreManager.deleteBiometricKey()
            }
            true
        } finally {
            newKek?.let { Arrays.fill(it, 0.toByte()) }
            unwrappedPayload.wipe()
        }
        }
        }
    }
}
