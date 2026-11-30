package com.tpeditz.privatevault.v2.sync

import com.tpeditz.privatevault.v2.data.BackupExportScope
import com.tpeditz.privatevault.v2.data.EncryptedBackupV2Engine
import com.tpeditz.privatevault.v2.data.InMemoryVaultDao
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.security.CryptoEngine
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AutoCloudBackupKeyStoreReliabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class InMemoryAesGcmBackend : AutoCloudBackupKeyStore.RecoveryCipherBackend {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()

        override fun encrypt(plainBytes: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
            val iv = ByteArray(12).also(rng::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return iv to cipher.doFinal(plainBytes)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray, aad: ByteArray?): ByteArray? {
            return runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                if (aad != null) cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            }.getOrNull()
        }

        fun encryptLegacyV1(plainBytes: ByteArray): ByteArray {
            val iv = ByteArray(12).also(rng::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plainBytes)
            val bb = ByteBuffer.allocate(4 + iv.size + ct.size)
            bb.putInt(iv.size)
            bb.put(iv)
            bb.put(ct)
            return bb.array()
        }
    }

    @Test
    fun successfulReplacementCommitsNewPasswordAndMigratesFromV1() {
        val dir = tempFolder.newFolder("keystore_ok")
        val backend = InMemoryAesGcmBackend()

        // Seed a legacy V1 wrapped credential file (no PVACK2 magic/AAD) to verify seamless migration.
        val legacyPwd = "LegacyBackupPass#1234"
        File(dir, AutoCloudBackupKeyStore.WRAPPED_FILE_NAME).writeBytes(
            backend.encryptLegacyV1(legacyPwd.toByteArray(StandardCharsets.UTF_8))
        )
        assertTrue(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir))
        val readV1 = AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend)
        assertArrayEquals(legacyPwd.toCharArray(), readV1)

        // Replace with a new V2 PVACK2-authenticated recovery password.
        val newPwd = "UpdatedStrongBackup#2026!"
        val res = AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
            dir = dir,
            passwordChars = newPwd.toCharArray(),
            backend = backend
        )
        assertTrue(res is AutoCloudBackupKeyStore.StoreResult.Success)
        val readV2 = AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend)
        assertArrayEquals(newPwd.toCharArray(), readV2)
        assertFalse(File(dir, AutoCloudBackupKeyStore.BACKUP_FILE_NAME).exists())
        assertFalse(File(dir, AutoCloudBackupKeyStore.TEMP_FILE_NAME).exists())
    }

    @Test
    fun failedWriteVerificationOrRenamePreservesExistingValidConfiguration() {
        val dir = tempFolder.newFolder("keystore_fail")
        val backend = InMemoryAesGcmBackend()

        val initialPwd = "OriginalValidRecovery#2026!"
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir,
                initialPwd.toCharArray(),
                backend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        // Case 1: New temp write fails (e.g., ENOSPC) -> existing config intact.
        val diskFullOps = object : AutoCloudBackupKeyStore.FileOps {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                throw IOException("No space left on device")
            }

            override fun rename(from: File, to: File) = from.renameTo(to)
            override fun delete(file: File) = !file.exists() || file.delete()
        }
        val diskFullRes = AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
            dir = dir,
            passwordChars = "ReplacementThatFailsWrite#1".toCharArray(),
            backend = backend,
            fileOps = diskFullOps
        )
        assertTrue(diskFullRes is AutoCloudBackupKeyStore.StoreResult.Failure)
        assertArrayEquals(initialPwd.toCharArray(), AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend))

        // Case 2: Commit rename (temp -> target) fails after target -> backup swap -> rollback restores initial config.
        val commitFailOps = object : AutoCloudBackupKeyStore.FileOps {
            override fun writeAndSync(file: File, bytes: ByteArray) = file.writeBytes(bytes)
            override fun rename(from: File, to: File): Boolean {
                if (from.name == AutoCloudBackupKeyStore.TEMP_FILE_NAME &&
                    to.name == AutoCloudBackupKeyStore.WRAPPED_FILE_NAME
                ) {
                    return false
                }
                return from.renameTo(to)
            }

            override fun delete(file: File) = !file.exists() || file.delete()
        }
        val commitFailRes = AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
            dir = dir,
            passwordChars = "ReplacementFailsCommit#2".toCharArray(),
            backend = backend,
            fileOps = commitFailOps
        )
        assertTrue(commitFailRes is AutoCloudBackupKeyStore.StoreResult.Failure)
        assertArrayEquals(initialPwd.toCharArray(), AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend))
        assertFalse(File(dir, AutoCloudBackupKeyStore.TEMP_FILE_NAME).exists())
    }

    @Test
    fun interruptedReplacementRecoversBackupAndEndToEndBackupRestoreSucceeds() = runBlocking {
        val dir = tempFolder.newFolder("keystore_recover")
        val backend = InMemoryAesGcmBackend()

        val initialPwd = "RecoverableCloudPass#2026!"
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir,
                initialPwd.toCharArray(),
                backend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        // Simulate crash immediately after moving target -> backup, leaving orphaned .tmp and missing .enc.
        val target = File(dir, AutoCloudBackupKeyStore.WRAPPED_FILE_NAME)
        val backup = File(dir, AutoCloudBackupKeyStore.BACKUP_FILE_NAME)
        val temp = File(dir, AutoCloudBackupKeyStore.TEMP_FILE_NAME)
        assertTrue(target.renameTo(backup))
        temp.writeBytes(byteArrayOf(1, 2, 3))

        assertTrue(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir))
        val recoveredPwd = AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend)
        assertNotNull(recoveredPwd)
        assertArrayEquals(initialPwd.toCharArray(), recoveredPwd)
        assertFalse(temp.exists())
        assertFalse(backup.exists())

        // Verify the recovered password produces a valid V3 backup snapshot and restores into a fresh vault.
        val dao = InMemoryVaultDao()
        val sm = VaultSessionManager()
        val unlocked = sm.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x11 }, false)
        val repo = VaultRepository(dao, sm, tempFolder.newFolder("r_files"), tempFolder.newFolder("r_cache"))
        val note = NoteRecord(id = "n-auto-1", title = "Key Custody Check", body = "Synthetic test note")
        repo.saveItem(note, expectedSessionId = unlocked.sessionId)

        val baos = ByteArrayOutputStream()
        repo.createAuthoritativeStreamingBackup(
            items = listOf(note),
            backupPasswordChars = recoveredPwd!!,
            outputStream = baos,
            expectedSessionId = unlocked.sessionId,
            kdfParams = CryptoEngine.KdfParams(memoryKb = 4096, iterations = 1, parallelism = 1)
        )
        val stagingDir = tempFolder.newFolder("r_staging")
        val staged = ByteArrayInputStream(baos.toByteArray()).use { bis ->
            EncryptedBackupV2Engine.inspectAndStageBackup(
                inputStream = bis,
                backupPasswordChars = initialPwd.toCharArray(),
                stagingDir = stagingDir
            )
        }
        assertEquals(BackupExportScope.ALL_DATA, staged.payload.exportScope)
        assertEquals(1, staged.payload.items.size)
        assertEquals("Key Custody Check", (staged.payload.items.single() as NoteRecord).title)
    }

    @Test
    fun corruptedTempWriteVerificationFailurePreservesExistingConfig() {
        val dir = tempFolder.newFolder("keystore_verify_fail")
        val initialBackend = InMemoryAesGcmBackend()
        val initialPwd = "KeepExistingValidKey#2026"
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir,
                initialPwd.toCharArray(),
                initialBackend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        // Backend whose decrypt returns corrupted bytes during verification step, keeping initialBackend valid on target.
        val verifyFailBackend = object : AutoCloudBackupKeyStore.RecoveryCipherBackend {
            override fun encrypt(plainBytes: ByteArray, aad: ByteArray) = initialBackend.encrypt(plainBytes, aad)
            override fun decrypt(iv: ByteArray, ciphertext: ByteArray, aad: ByteArray?): ByteArray =
                byteArrayOf(0x00, 0x01)
        }
        val res = AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
            dir = dir,
            passwordChars = "ShouldFailVerification#2026".toCharArray(),
            backend = verifyFailBackend
        )
        assertTrue(res is AutoCloudBackupKeyStore.StoreResult.Failure)
        assertArrayEquals(initialPwd.toCharArray(), AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, initialBackend))
        assertFalse(File(dir, AutoCloudBackupKeyStore.TEMP_FILE_NAME).exists())
    }

    @Test
    fun realSessionGateBlocksNullWipedAndDecoySessions() {
        val dir = tempFolder.newFolder("keystore_gate")
        val backend = InMemoryAesGcmBackend()
        val storedRes = AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
            dir,
            "GuardTestPass#2026".toCharArray(),
            backend
        )
        assertTrue(storedRes is AutoCloudBackupKeyStore.StoreResult.Success)

        val activeReal = VaultSessionManager.SessionState.Unlocked(
            sessionId = 10L,
            slotId = VaultSessionManager.REAL_SLOT,
            internalDekBytes = ByteArray(32) { 1 },
            isDecoyConfiguredInRealVault = false
        )
        val fakeDecoy = VaultSessionManager.SessionState.Unlocked(
            sessionId = 11L,
            slotId = VaultSessionManager.DECOY_SLOT,
            internalDekBytes = ByteArray(32) { 2 },
            isDecoyConfiguredInRealVault = false
        )
        val wipedReal = VaultSessionManager.SessionState.Unlocked(
            sessionId = 12L,
            slotId = VaultSessionManager.REAL_SLOT,
            internalDekBytes = ByteArray(32) { 3 },
            isDecoyConfiguredInRealVault = false
        ).apply { wipeKeyMaterial() }

        assertFalse(AutoCloudBackupKeyStore.canAuthorizeRealSession(null))
        assertFalse(AutoCloudBackupKeyStore.canAuthorizeRealSession(fakeDecoy))
        assertFalse(AutoCloudBackupKeyStore.canAuthorizeRealSession(wipedReal))
        assertTrue(AutoCloudBackupKeyStore.canAuthorizeRealSession(activeReal))
    }

    @Test
    fun nonSensitiveConfiguredStatusCheckDoesNotDecryptKeyMaterial() {
        val dir = tempFolder.newFolder("locked_status")
        val backend = InMemoryAesGcmBackend()
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir = dir,
                passwordChars = "CorrectHorseBattery99!".toCharArray(),
                backend = backend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        // Passing backend = null mirrors locked-background hasRecoveryPassword(context):
        // validates structural header without decrypting key material.
        assertTrue(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir, backend = null))

        // Corrupting the file below minimum header+tag length reports false cleanly.
        File(dir, AutoCloudBackupKeyStore.WRAPPED_FILE_NAME).writeBytes(ByteArray(8))
        assertFalse(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir, backend = null))
    }

    @Test
    fun readOnlyStatusCheckLeavesAllRecoveryArtifactsUntouched() {
        val dir = tempFolder.newFolder("readonly_status_preserve")
        val backend = InMemoryAesGcmBackend()
        val originalPwd = "ValidRecoveryPass99!".toCharArray()
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir = dir,
                passwordChars = originalPwd,
                backend = backend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        // Simulate interrupted replacement state: .bak holds valid credential, .enc missing, .tmp leftover
        val target = File(dir, AutoCloudBackupKeyStore.WRAPPED_FILE_NAME)
        val backup = File(dir, AutoCloudBackupKeyStore.BACKUP_FILE_NAME)
        val temp = File(dir, AutoCloudBackupKeyStore.TEMP_FILE_NAME)
        assertTrue(target.renameTo(backup))
        val bakBytes = backup.readBytes()
        val tmpBytes = byteArrayOf(1, 2, 3, 4, 5)
        temp.writeBytes(tmpBytes)

        // Read-only status check must report configured=true WITHOUT renaming .bak or deleting .tmp
        assertTrue(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir, backend = null))
        assertFalse("Read-only check must not rename .bak to .enc", target.exists())
        assertTrue("Read-only check must preserve .bak", backup.exists())
        assertTrue("Read-only check must preserve .tmp", temp.exists())
        assertArrayEquals(bakBytes, backup.readBytes())
        assertArrayEquals(tmpBytes, temp.readBytes())

        // Subsequent authorized session-gated read reconciles .bak -> .enc and recovers original password
        val recovered = AutoCloudBackupKeyStore.readRecoveryPasswordFromDir(dir, backend)
        assertArrayEquals(originalPwd, recovered)
        assertTrue(target.exists())
        assertFalse(temp.exists())
    }

    @Test
    fun readOnlyStatusCheckConsidersValidBackupWhenTargetIsCorruptedWithoutMutating() {
        val dir = tempFolder.newFolder("readonly_corrupt_target_valid_bak")
        val backend = InMemoryAesGcmBackend()
        val originalPwd = "ValidRecoveryPass99!".toCharArray()
        assertTrue(
            AutoCloudBackupKeyStore.storeRecoveryPasswordInDir(
                dir = dir,
                passwordChars = originalPwd,
                backend = backend
            ) is AutoCloudBackupKeyStore.StoreResult.Success
        )

        val target = File(dir, AutoCloudBackupKeyStore.WRAPPED_FILE_NAME)
        val backup = File(dir, AutoCloudBackupKeyStore.BACKUP_FILE_NAME)
        assertTrue(target.renameTo(backup))
        val corruptTargetBytes = byteArrayOf(0x00, 0x01, 0x02)
        target.writeBytes(corruptTargetBytes)
        val bakBytes = backup.readBytes()

        // Even when .enc is truncated/corrupt, valid .bak makes read-only status true without mutating files
        assertTrue(AutoCloudBackupKeyStore.hasRecoveryPasswordInDir(dir, backend = null))
        assertArrayEquals(corruptTargetBytes, target.readBytes())
        assertArrayEquals(bakBytes, backup.readBytes())
    }
}
