package com.tpeditz.privatevault.v2.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.tpeditz.privatevault.v2.security.SafeVaultLogger
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed wrapper for the user's intentionally chosen automatic
 * cloud backup recovery password.
 *
 * Security & Durability Boundaries:
 * - Never stores plaintext passwords or keys in DataStore, logs, or WorkManager input data.
 * - Uses AES-256-GCM inside AndroidKeyStore (`PVACK2` framed with AAD) plus V1 read compatibility.
 * - Synchronized atomic two-phase replacement with `.bak` rollback preserves any existing valid
 *   configuration if encryption, temp write/fsync, verification, or rename fails.
 * - Application-level session gating (`canAuthorizeRealSession`) restricts plaintext recovery
 *   passphrase retrieval and authenticated validation strictly to an active, non-wiped `REAL_SLOT`
 *   session; non-sensitive status checks (`hasRecoveryPassword`) inspect only file structure without
 *   decrypting key material while locked. Note: application-level session checks are not a
 *   hardware-enforced user-authentication gate and do not protect against an already-compromised
 *   device or process.
 */
object AutoCloudBackupKeyStore {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "pv2_auto_cloud_recovery_key_v1"
    internal const val WRAPPED_FILE_NAME = "auto_cloud_recovery_pwd.enc"
    internal const val BACKUP_FILE_NAME = "auto_cloud_recovery_pwd.enc.bak"
    internal const val TEMP_FILE_NAME = "auto_cloud_recovery_pwd.enc.tmp"
    private const val FORMAT_V2_MAGIC = "PVACK2"
    private val FORMAT_V2_AAD = "PV2-AUTO-CLOUD-KEY-V2".toByteArray(StandardCharsets.UTF_8)
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    // Synchronizes all wrapped-credential reads, replacements, reconciliations, and deletions
    // across ViewModel and WorkManager threads.
    private val ioLock = Any()

    sealed class StoreResult {
        data object Success : StoreResult()
        data class Failure(val userMessage: String) : StoreResult()
    }

    internal interface RecoveryCipherBackend {
        fun encrypt(plainBytes: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray>
        fun decrypt(iv: ByteArray, ciphertext: ByteArray, aad: ByteArray?): ByteArray?
    }

    internal interface FileOps {
        fun writeAndSync(file: File, bytes: ByteArray)
        fun rename(from: File, to: File): Boolean
        fun delete(file: File): Boolean
    }

    private object AndroidKeyStoreBackend : RecoveryCipherBackend {
        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }

        override fun encrypt(plainBytes: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            cipher.updateAAD(aad)
            return cipher.iv to cipher.doFinal(plainBytes)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray, aad: ByteArray?): ByteArray? {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val secretKey = ks.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            if (aad != null) {
                cipher.updateAAD(aad)
            }
            return cipher.doFinal(ciphertext)
        }
    }

    private object DefaultFileOps : FileOps {
        override fun writeAndSync(file: File, bytes: ByteArray) {
            FileOutputStream(file).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
        }

        override fun rename(from: File, to: File): Boolean = from.renameTo(to)

        override fun delete(file: File): Boolean = !file.exists() || file.delete()
    }

    private fun wrappedFile(dir: File): File = File(dir, WRAPPED_FILE_NAME)
    private fun backupFile(dir: File): File = File(dir, BACKUP_FILE_NAME)
    private fun tempFile(dir: File): File = File(dir, TEMP_FILE_NAME)

    internal fun reconcileInterruptedReplacement(
        dir: File,
        fileOps: FileOps = DefaultFileOps,
        backend: RecoveryCipherBackend? = null
    ) {
        synchronized(ioLock) {
            val target = wrappedFile(dir)
            val backup = backupFile(dir)
            val temp = tempFile(dir)
            if (!target.exists() && backup.exists()) {
                // A previous replacement moved target -> backup before committing temp -> target; restore valid backup.
                runCatching { fileOps.rename(backup, target) }
            }
            if (target.exists() && backup.exists()) {
                // Committed target exists alongside leftover backup; verify target authenticity/structure
                // before retiring backup (never rely on file length alone).
                val targetAuthentic = isBlobAuthenticOrWellFormed(target, backend)
                if (targetAuthentic) {
                    runCatching { fileOps.delete(backup) }
                } else if (isBlobAuthenticOrWellFormed(backup, backend)) {
                    runCatching {
                        fileOps.delete(target)
                        fileOps.rename(backup, target)
                    }
                }
            }
            if (temp.exists()) {
                runCatching { fileOps.delete(temp) }
            }
        }
    }

    private fun isBlobAuthenticOrWellFormed(file: File, backend: RecoveryCipherBackend?): Boolean {
        if (!file.exists() || file.length() <= 4 + GCM_IV_BYTES + 16) return false
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        if (backend != null) {
            val plain = runCatching { decryptWrappedBytes(bytes, backend) }.getOrNull()
            if (plain != null) {
                Arrays.fill(plain, 0.toByte())
                return true
            }
            return false
        }
        return hasValidWrappedStructure(bytes)
    }

    private fun hasValidWrappedStructure(all: ByteArray): Boolean {
        if (all.size <= 4 + GCM_IV_BYTES + 16) return false
        val magicBytes = FORMAT_V2_MAGIC.toByteArray(StandardCharsets.US_ASCII)
        val isV2 = all.size > magicBytes.size + 4 + GCM_IV_BYTES + 16 &&
            all.copyOfRange(0, magicBytes.size).contentEquals(magicBytes)
        val offset = if (isV2) magicBytes.size else 0
        val bb = ByteBuffer.wrap(all, offset, all.size - offset)
        val ivLen = bb.int
        return ivLen in 12..16 && bb.remaining() > ivLen + 16
    }

    /**
     * Non-sensitive configuration status check safe to call while the vault is locked:
     * verifies wrapped-file presence and structural header without invoking Keystore decryption.
     */
    fun hasRecoveryPassword(context: Context): Boolean =
        hasRecoveryPasswordInDir(context.filesDir, backend = null)

    /**
     * Authenticated credential validation gated strictly to an active, non-wiped REAL_SLOT session.
     */
    fun hasVerifiedRecoveryPasswordForRealSession(
        context: Context,
        session: VaultSessionManager.SessionState.Unlocked?
    ): Boolean {
        if (!canAuthorizeRealSession(session)) return false
        return hasRecoveryPasswordInDir(context.filesDir, AndroidKeyStoreBackend)
    }

    internal fun hasRecoveryPasswordInDir(
        dir: File,
        backend: RecoveryCipherBackend? = null
    ): Boolean = synchronized(ioLock) {
        if (backend == null) {
            // Read-only non-destructive status check: inspect file presence/structure only.
            // Never decrypt, rename, remove, overwrite, or retire recovery artifacts here.
            val target = wrappedFile(dir)
            val backup = backupFile(dir)
            return@synchronized isBlobAuthenticOrWellFormed(target, backend = null) ||
                isBlobAuthenticOrWellFormed(backup, backend = null)
        }
        // Authenticated validation path (session-gated): may safely reconcile & verify.
        reconcileInterruptedReplacement(dir, DefaultFileOps, backend)
        val file = wrappedFile(dir)
        isBlobAuthenticOrWellFormed(file, backend)
    }

    fun storeRecoveryPassword(context: Context, passwordChars: CharArray): Boolean =
        storeRecoveryPasswordResult(context, passwordChars) is StoreResult.Success

    fun storeRecoveryPasswordResult(context: Context, passwordChars: CharArray): StoreResult =
        storeRecoveryPasswordInDir(
            dir = context.filesDir,
            passwordChars = passwordChars,
            backend = AndroidKeyStoreBackend,
            fileOps = DefaultFileOps
        )

    internal fun storeRecoveryPasswordInDir(
        dir: File,
        passwordChars: CharArray,
        backend: RecoveryCipherBackend,
        fileOps: FileOps = DefaultFileOps
    ): StoreResult = synchronized(ioLock) {
        if (passwordChars.isEmpty() || passwordChars.all { it.isWhitespace() }) {
            return StoreResult.Failure("Backup recovery password cannot be empty.")
        }

        reconcileInterruptedReplacement(dir, fileOps, backend)

        val charBuf = CharBuffer.wrap(passwordChars)
        val byteBuf = StandardCharsets.UTF_8.encode(charBuf)
        val plainBytes = ByteArray(byteBuf.remaining())
        byteBuf.get(plainBytes)

        var encodedBlob: ByteArray? = null
        var verifyPlain: ByteArray? = null
        val target = wrappedFile(dir)
        val temp = tempFile(dir)
        val backup = backupFile(dir)

        return try {
            val (iv, ciphertext) = backend.encrypt(plainBytes, FORMAT_V2_AAD)
            val magicBytes = FORMAT_V2_MAGIC.toByteArray(StandardCharsets.US_ASCII)
            val totalLen = magicBytes.size + 4 + iv.size + ciphertext.size
            val blob = ByteArray(totalLen)
            encodedBlob = blob

            ByteBuffer.wrap(blob).apply {
                put(magicBytes)
                putInt(iv.size)
                put(iv)
                put(ciphertext)
            }

            fileOps.delete(temp)
            fileOps.writeAndSync(temp, blob)

            // Verify staged file exists and decrypts cleanly back to expected plaintext BEFORE touching target.
            val readBack = temp.readBytes()
            val decodedForVerify = decryptWrappedBytes(readBack, backend)
            verifyPlain = decodedForVerify
            if (decodedForVerify == null || !decodedForVerify.contentEquals(plainBytes)) {
                fileOps.delete(temp)
                return StoreResult.Failure(
                    "Could not verify the new recovery password on device. Your previous backup setup was preserved."
                )
            }

            val hadExistingTarget = target.exists()
            if (hadExistingTarget) {
                fileOps.delete(backup)
                if (!fileOps.rename(target, backup)) {
                    fileOps.delete(temp)
                    return StoreResult.Failure(
                        "Could not safely update recovery password. Your previous backup setup was preserved."
                    )
                }
            }

            if (!fileOps.rename(temp, target)) {
                if (hadExistingTarget && backup.exists()) {
                    fileOps.rename(backup, target)
                }
                fileOps.delete(temp)
                return StoreResult.Failure(
                    "Could not commit the new recovery password. Your previous backup setup was restored."
                )
            }

            if (backup.exists()) {
                fileOps.delete(backup)
            }
            StoreResult.Success
        } catch (e: Exception) {
            SafeVaultLogger.e("CloudKeyStore", "Failed to replace wrapped recovery password safely", e)
            runCatching { fileOps.delete(temp) }
            if (!target.exists() && backup.exists()) {
                runCatching { fileOps.rename(backup, target) }
            }
            StoreResult.Failure(
                "Could not protect recovery password on this device. Your previous backup setup was preserved."
            )
        } finally {
            Arrays.fill(plainBytes, 0.toByte())
            encodedBlob?.let { Arrays.fill(it, 0.toByte()) }
            verifyPlain?.let { Arrays.fill(it, 0.toByte()) }
            if (byteBuf.hasArray()) {
                Arrays.fill(byteBuf.array(), 0.toByte())
            }
        }
    }

    /**
     * Authorizes retrieval of the locally wrapped backup recovery password strictly for an active,
     * non-wiped REAL_SLOT vault session (used during snapshot preparation). Locked and Decoy sessions
     * are denied cleanly.
     */
    internal fun canAuthorizeRealSession(session: VaultSessionManager.SessionState.Unlocked?): Boolean =
        session != null && !session.isWiped && session.slotId == VaultSessionManager.REAL_SLOT

    fun readRecoveryPasswordForRealSession(
        context: Context,
        session: VaultSessionManager.SessionState.Unlocked?
    ): CharArray? {
        if (!canAuthorizeRealSession(session)) {
            return null
        }
        return readRecoveryPasswordOrNull(context)
    }

    private fun readRecoveryPasswordOrNull(context: Context): CharArray? =
        readRecoveryPasswordFromDir(context.filesDir, AndroidKeyStoreBackend)

    private fun decryptWrappedBytes(all: ByteArray, backend: RecoveryCipherBackend): ByteArray? {
        if (all.size <= 4 + GCM_IV_BYTES + 16) return null
        val magicBytes = FORMAT_V2_MAGIC.toByteArray(StandardCharsets.US_ASCII)
        val isV2 = all.size > magicBytes.size + 4 + GCM_IV_BYTES + 16 &&
            all.copyOfRange(0, magicBytes.size).contentEquals(magicBytes)
        val offset = if (isV2) magicBytes.size else 0

        val bb = ByteBuffer.wrap(all, offset, all.size - offset)
        val ivLen = bb.int
        if (ivLen !in 12..16 || bb.remaining() <= ivLen + 16) return null
        val iv = ByteArray(ivLen)
        bb.get(iv)
        val ciphertext = ByteArray(bb.remaining())
        bb.get(ciphertext)
        return backend.decrypt(iv, ciphertext, if (isV2) FORMAT_V2_AAD else null)
    }

    internal fun readRecoveryPasswordFromDir(
        dir: File,
        backend: RecoveryCipherBackend
    ): CharArray? = synchronized(ioLock) {
        reconcileInterruptedReplacement(dir, DefaultFileOps, backend)
        val file = wrappedFile(dir)
        if (!file.exists() || file.length() <= 4 + GCM_IV_BYTES + 16) return null

        var plainBytes: ByteArray? = null
        var charArrayBacking: CharArray? = null
        return try {
            val all = file.readBytes()
            val decrypted = decryptWrappedBytes(all, backend) ?: return null
            plainBytes = decrypted

            val charBuf = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(decrypted))
            val result = CharArray(charBuf.remaining())
            charBuf.get(result)
            if (charBuf.hasArray()) {
                charArrayBacking = charBuf.array()
            }
            result
        } catch (e: Exception) {
            SafeVaultLogger.w("CloudKeyStore", "Could not unwrap recovery password", e)
            null
        } finally {
            plainBytes?.let { Arrays.fill(it, 0.toByte()) }
            charArrayBacking?.let { Arrays.fill(it, '\u0000') }
        }
    }

    fun clearRecoveryPassword(context: Context) {
        synchronized(ioLock) {
            clearRecoveryPasswordInDir(context.filesDir)
            runCatching {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS)
                }
            }
        }
    }

    internal fun clearRecoveryPasswordInDir(dir: File) {
        synchronized(ioLock) {
            runCatching { wrappedFile(dir).delete() }
            runCatching { tempFile(dir).delete() }
            runCatching { backupFile(dir).delete() }
        }
    }
}
