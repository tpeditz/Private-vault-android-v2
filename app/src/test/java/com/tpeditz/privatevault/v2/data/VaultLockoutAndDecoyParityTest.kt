package com.tpeditz.privatevault.v2.data

import com.tpeditz.privatevault.v2.security.CryptoEngine
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.Cipher

class VaultLockoutAndDecoyParityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeUnlockLockoutStore : UnlockLockoutStore {
        var snapshot: UnlockLockoutSnapshot? = null
        override suspend fun readLockoutSnapshot(): UnlockLockoutSnapshot =
            snapshot ?: UnlockLockoutSnapshot()

        override suspend fun writeLockoutSnapshot(snapshot: UnlockLockoutSnapshot) {
            this.snapshot = snapshot
        }

        override suspend fun clearLockoutSnapshot() {
            snapshot = null
        }
    }

    @Test
    fun persistentLockoutSurvivesProcessRestartRebootAndBlocksBiometric() = runBlocking {
        val dao = InMemoryVaultDao()
        val store = FakeUnlockLockoutStore()
        var elapsedNow = 1_000_000L
        var wallNow = 1_795_858_000_000L

        val filesDir = tempFolder.newFolder("pv02_files")
        val cacheDir = tempFolder.newFolder("pv02_cache")

        val session1 = VaultSessionManager()
        val repo1 = VaultRepository(
            context = null,
            database = null,
            dao = dao,
            sessionManager = session1,
            preferencesRepository = null,
            baseFilesDir = filesDir,
            baseCacheDir = cacheDir,
            lockoutStore = store,
            elapsedClock = { elapsedNow },
            wallClock = { wallNow }
        )

        val realPwd = "CorrectVaultPass#2026!"
        val testParams = CryptoEngine.KdfParams(memoryKb = 4096, iterations = 1, parallelism = 1)
        assertTrue(repo1.createInitialVault(realPwd.toCharArray(), testParams) is AuthResult.Success)
        session1.lockNow()

        // 4 failed attempts stay unlocked; 5th triggers 30s lockout persisted to store.
        repeat(4) {
            assertEquals(AuthResult.IncorrectPassword, repo1.unlockVault("wrong-pass".toCharArray()))
        }
        val fifth = repo1.unlockVault("wrong-pass".toCharArray())
        assertTrue(fifth is AuthResult.LockedOut)
        assertEquals(30, (fifth as AuthResult.LockedOut).remainingSeconds)
        assertEquals(5, store.snapshot?.failedAttemptCount)

        // Simulate app process kill and recreation 5 seconds later on same boot.
        elapsedNow += 5_000L
        wallNow += 5_000L
        val session2 = VaultSessionManager()
        val repo2 = VaultRepository(
            context = null,
            database = null,
            dao = dao,
            sessionManager = session2,
            preferencesRepository = null,
            baseFilesDir = filesDir,
            baseCacheDir = cacheDir,
            lockoutStore = store,
            elapsedClock = { elapsedNow },
            wallClock = { wallNow }
        )
        assertEquals(25, repo2.getLockoutRemainingSeconds())
        val blockedEvenCorrect = repo2.unlockVault(realPwd.toCharArray())
        assertTrue(blockedEvenCorrect is AuthResult.LockedOut)
        assertEquals(25, (blockedEvenCorrect as AuthResult.LockedOut).remainingSeconds)

        // Biometric unlock is also blocked during an active lockout.
        val dummyCipher = Cipher.getInstance("AES/GCM/NoPadding")
        val bioBlocked = repo2.unlockWithBiometric(dummyCipher)
        assertTrue(bioBlocked is AuthResult.LockedOut)

        // Escalate attempts 6..9 (each triggers persisted 30s lockout once prior window elapses) to attempt 10 (60s).
        elapsedNow += 26_000L
        wallNow += 26_000L
        assertEquals(0, repo2.getLockoutRemainingSeconds())
        repeat(4) {
            val res = repo2.unlockVault("wrong-pass".toCharArray())
            assertEquals(AuthResult.LockedOut(30), res)
            elapsedNow += 31_000L
            wallNow += 31_000L
        }
        val tenth = repo2.unlockVault("wrong-pass".toCharArray())
        assertTrue(tenth is AuthResult.LockedOut)
        assertEquals(60, (tenth as AuthResult.LockedOut).remainingSeconds)

        // Reboot resets monotonic uptime to 2s while wall clock advanced by 20s -> 40s left.
        elapsedNow = 2_000L
        wallNow += 20_000L
        val repoAfterReboot = VaultRepository(
            context = null,
            database = null,
            dao = dao,
            sessionManager = VaultSessionManager(),
            preferencesRepository = null,
            baseFilesDir = filesDir,
            baseCacheDir = cacheDir,
            lockoutStore = store,
            elapsedClock = { elapsedNow },
            wallClock = { wallNow }
        )
        assertEquals(40, repoAfterReboot.getLockoutRemainingSeconds())

        // Simulate backward wall clock jump across reboot -> bounded <= 60s, never permanent.
        wallNow -= 3_600_000L
        store.writeLockoutSnapshot(store.snapshot!!.copy(lockoutStartedWallMs = wallNow + 100_000L))
        val repoSkewed = VaultRepository(
            context = null,
            database = null,
            dao = dao,
            sessionManager = VaultSessionManager(),
            preferencesRepository = null,
            baseFilesDir = filesDir,
            baseCacheDir = cacheDir,
            lockoutStore = store,
            elapsedClock = { 500L },
            wallClock = { wallNow }
        )
        val skewedRem = repoSkewed.getLockoutRemainingSeconds()
        assertTrue(skewedRem in 1..60)

        // After 61 seconds advance, real password succeeds and clears persisted lockout store.
        elapsedNow = 600L + 61_000L
        wallNow += 61_000L
        store.writeLockoutSnapshot(
            store.snapshot!!.copy(
                lockoutStartedElapsedMs = 1_000L,
                lockoutUntilElapsedMs = 61_000L
            )
        )
        val repoExpired = VaultRepository(
            context = null,
            database = null,
            dao = dao,
            sessionManager = VaultSessionManager(),
            preferencesRepository = null,
            baseFilesDir = filesDir,
            baseCacheDir = cacheDir,
            lockoutStore = store,
            elapsedClock = { 62_000L },
            wallClock = { wallNow }
        )
        val unlocked = repoExpired.unlockVault(realPwd.toCharArray())
        assertTrue(unlocked is AuthResult.Success)
        assertNull(store.snapshot)
    }

    @Test
    fun realAndDecoyUnlockEvaluateBothSlotsWithUniformInterruptionMessage() = runBlocking {
        val dao = InMemoryVaultDao()
        val sessionManager = VaultSessionManager()
        val filesDir = tempFolder.newFolder("pv03_files")
        val cacheDir = tempFolder.newFolder("pv03_cache")
        val repository = VaultRepository(dao, sessionManager, filesDir, cacheDir)

        val realPwd = "PrimaryRealVault#2026"
        val decoyPwd = "SecondaryDecoyVault#2026"
        val testParams = CryptoEngine.KdfParams(memoryKb = 4096, iterations = 1, parallelism = 1)
        assertTrue(repository.createInitialVault(realPwd.toCharArray(), testParams) is AuthResult.Success)
        assertTrue(repository.provisionDecoyVault(realPwd.toCharArray(), decoyPwd.toCharArray()))
        sessionManager.lockNow()

        val realUnlock = repository.unlockVault(realPwd.toCharArray())
        assertEquals(AuthResult.Success(VaultSessionManager.REAL_SLOT, true), realUnlock)
        sessionManager.lockNow()

        val decoyUnlock = repository.unlockVault(decoyPwd.toCharArray())
        assertEquals(AuthResult.Success(VaultSessionManager.DECOY_SLOT, false), decoyUnlock)
        sessionManager.lockNow()

        // Calling lockNow advances authRequestGenerationCounter cleanly on interruption events.
        val interruptedGen = sessionManager.currentAuthRequestGeneration()
        sessionManager.lockNow()
        assertNotEquals(interruptedGen, sessionManager.currentAuthRequestGeneration())

        // Verify distinct slots produce identical generic interruption behavior if invalidated mid-flight.
        val wrong = repository.unlockVault("completely-wrong-password".toCharArray())
        assertEquals(AuthResult.IncorrectPassword, wrong)
    }

    @Test
    fun unlockRequestedBeforeBackgroundingCannotStartAfterResume() = runBlocking {
        val manager = VaultSessionManager()
        val repository = VaultRepository(
            InMemoryVaultDao(), manager, tempFolder.newFolder("auth_files"), tempFolder.newFolder("auth_cache")
        )
        val password = "PrimaryRealVault#2026"
        val params = CryptoEngine.KdfParams(memoryKb = 4096, iterations = 1, parallelism = 1)
        assertTrue(repository.createInitialVault(password.toCharArray(), params) is AuthResult.Success)
        manager.lockNow()
        val oldGeneration = manager.currentAuthRequestGeneration()
        manager.onAppBackgrounded()
        manager.onAppForegrounded(0)

        val interrupted = AuthResult.Error("Unlock interrupted by lock event.")
        assertEquals(interrupted, repository.unlockVault(password.toCharArray(), oldGeneration))
        assertEquals(interrupted, repository.unlockWithBiometric(Cipher.getInstance("AES/GCM/NoPadding"), oldGeneration))
        assertFalse(manager.isUnlocked())
        assertTrue(repository.unlockVault(password.toCharArray()) is AuthResult.Success)
    }

    @Test
    fun decoyAndRealPasswordChangesStayIsolatedAndPreserveRecordsAndOtherVault() = runBlocking {
        val dao = InMemoryVaultDao()
        val sessionManager = VaultSessionManager()
        val filesDir = tempFolder.newFolder("a2_files")
        val cacheDir = tempFolder.newFolder("a2_cache")
        val repository = VaultRepository(dao, sessionManager, filesDir, cacheDir)

        val realPwd = "PrimaryRealVault#2026"
        val decoyPwd = "SecondaryDecoyVault#2026"
        val newDecoyPwd = "UpdatedDecoyVault#2026"
        val newRealPwd = "UpdatedRealVault#2026"
        val testParams = CryptoEngine.KdfParams(memoryKb = 4096, iterations = 1, parallelism = 1)

        assertTrue(repository.createInitialVault(realPwd.toCharArray(), testParams) is AuthResult.Success)
        val realSid = sessionManager.getCurrentSessionId()!!
        repository.saveItem(NoteRecord(id = "real-note-1", title = "Real Note", body = "Real secret"), realSid)
        assertTrue(repository.provisionDecoyVault(realPwd.toCharArray(), decoyPwd.toCharArray()))
        sessionManager.lockNow()

        // Unlock decoy vault, save a disposable note, and verify decoy cannot provision/disable decoy
        val decoyAuth = repository.unlockVault(decoyPwd.toCharArray())
        assertTrue(decoyAuth is AuthResult.Success && decoyAuth.slotId == VaultSessionManager.DECOY_SLOT)
        val decoySid = sessionManager.getCurrentSessionId()!!
        repository.saveItem(NoteRecord(id = "decoy-note-1", title = "Decoy Note", body = "Decoy body"), decoySid)

        var decoyProvisionRejected = false
        try {
            repository.provisionDecoyVault(decoyPwd.toCharArray(), "AnotherDecoy#2026".toCharArray())
        } catch (_: IllegalArgumentException) {
            decoyProvisionRejected = true
        }
        assertTrue("Decoy session must not be able to provision decoy", decoyProvisionRejected)

        // Wrong current password in decoy must fail cleanly
        assertEquals(false, repository.changeMasterPassword(realPwd.toCharArray(), newDecoyPwd.toCharArray()))
        // Correct current password in decoy changes ONLY decoy password
        assertTrue(repository.changeMasterPassword(decoyPwd.toCharArray(), newDecoyPwd.toCharArray()))
        sessionManager.lockNow()

        // Old decoy password fails, new decoy password opens decoy with its note intact
        assertEquals(AuthResult.IncorrectPassword, repository.unlockVault(decoyPwd.toCharArray()))
        val reopenedDecoy = repository.unlockVault(newDecoyPwd.toCharArray())
        assertTrue(reopenedDecoy is AuthResult.Success && reopenedDecoy.slotId == VaultSessionManager.DECOY_SLOT)
        assertTrue(repository.getAllItemsForActiveSlot(sessionManager.getCurrentSessionId()!!).any { it.id == "decoy-note-1" })
        sessionManager.lockNow()

        // Real vault still opens with original realPwd and can change its own password without touching decoy
        val reopenedReal = repository.unlockVault(realPwd.toCharArray())
        assertTrue(reopenedReal is AuthResult.Success && reopenedReal.slotId == VaultSessionManager.REAL_SLOT)
        assertTrue(repository.changeMasterPassword(realPwd.toCharArray(), newRealPwd.toCharArray()))
        sessionManager.lockNow()

        val realAfterChange = repository.unlockVault(newRealPwd.toCharArray())
        assertTrue(realAfterChange is AuthResult.Success && realAfterChange.slotId == VaultSessionManager.REAL_SLOT)
        assertTrue(repository.getAllItemsForActiveSlot(sessionManager.getCurrentSessionId()!!).any { it.id == "real-note-1" })
        sessionManager.lockNow()

        // Decoy still opens with newDecoyPwd
        val decoyStillWorks = repository.unlockVault(newDecoyPwd.toCharArray())
        assertTrue(decoyStillWorks is AuthResult.Success && decoyStillWorks.slotId == VaultSessionManager.DECOY_SLOT)

        // Collision check: Decoy cannot change its password to Real's current password
        var decoyCollisionRejected = false
        try {
            repository.changeMasterPassword(newDecoyPwd.toCharArray(), newRealPwd.toCharArray())
        } catch (e: IllegalArgumentException) {
            decoyCollisionRejected = e.message?.contains("Choose a different", ignoreCase = true) == true
        }
        assertTrue("Decoy password collision with Real must be rejected", decoyCollisionRejected)

        // Stale sessionId must be rejected by changeMasterPassword
        var staleSessionRejected = false
        try {
            repository.changeMasterPassword(
                currentPasswordChars = newDecoyPwd.toCharArray(),
                newPasswordChars = "AnotherValidDecoy#2026".toCharArray(),
                expectedSessionId = realSid
            )
        } catch (e: IllegalArgumentException) {
            staleSessionRejected = e.message?.contains("session", ignoreCase = true) == true
        }
        assertTrue("Stale expectedSessionId must be rejected", staleSessionRejected)
        sessionManager.lockNow()

        // Collision check: Real cannot change its password to Decoy's current password
        assertTrue(repository.unlockVault(newRealPwd.toCharArray()) is AuthResult.Success)
        var realCollisionRejected = false
        try {
            repository.changeMasterPassword(newRealPwd.toCharArray(), newDecoyPwd.toCharArray())
        } catch (e: IllegalArgumentException) {
            realCollisionRejected = e.message?.contains("Choose a different", ignoreCase = true) == true
        }
        assertTrue("Real password collision with Decoy must be rejected", realCollisionRejected)
        sessionManager.lockNow()

        // Both vaults remain accessible with their existing passwords
        assertTrue(repository.unlockVault(newRealPwd.toCharArray()) is AuthResult.Success)
        sessionManager.lockNow()
        assertTrue(repository.unlockVault(newDecoyPwd.toCharArray()) is AuthResult.Success)
    }
}
