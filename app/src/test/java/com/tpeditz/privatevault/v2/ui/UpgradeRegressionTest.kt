package com.tpeditz.privatevault.v2.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tpeditz.privatevault.v2.data.AppPreferencesRepository
import com.tpeditz.privatevault.v2.data.BackupExportScope
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.data.InMemoryVaultDao
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.SecureLinkRecord
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.ota.OtaUpdateManager
import com.tpeditz.privatevault.v2.security.SensitiveClipboardManager
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class UpgradeRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun editorMemorySurvivesActivityRecreationButClearsOnDiscardAndLock() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val sessions = VaultSessionManager()
        sessions.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x42 }, false)
        val repository = VaultRepository(InMemoryVaultDao(), sessions, tempFolder.newFolder(), tempFolder.newFolder())
        val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = VaultViewModel(
                context, repository, sessions, AppPreferencesRepository(context), SensitiveClipboardManager(context),
                OtaUpdateManager(context = context), GoogleDriveSyncManager()
            ) as T
        }
        val activity = org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        fun vm() = androidx.lifecycle.ViewModelProvider(activity.get(), factory)[VaultViewModel::class.java]
        val original = vm()
        ShadowLooper.idleMainLooper()
        val route = SecondaryDestination.PasswordEditor()
        original.navigateToSecondary(route)
        val first = original.currentEditor(route) as LoginDraft
        first.username.value = "dummy"
        activity.recreate()
        ShadowLooper.idleMainLooper()
        assertTrue(vm().currentEditor(route) === first)
        vm().navigateBack()
        vm().navigateToSecondary(route)
        assertTrue((vm().currentEditor(route) as LoginDraft).username.value.isEmpty())
        sessions.lockNow()
        assertEquals(null, vm().currentEditor(route))
        ShadowLooper.idleMainLooper()
        assertEquals(SecondaryDestination.None, vm().uiState.value.currentSecondary)
        activity.pause().stop().destroy()
    }

    @Test
    fun sharedSaveCompletionAppliesOnlyToTheDraftThatWasSubmitted() {
        val first = PendingShareDraft(1L, false, "First", "First share", isSaving = true)
        val second = PendingShareDraft(2L, true, "Second", "https://example.com")
        val stateWithNewShare = VaultUiState(pendingShareDraft = second)

        assertEquals(second, stateWithNewShare.finishPendingShareSave(first.id, true, null).pendingShareDraft)
        assertEquals(second, stateWithNewShare.finishPendingShareSave(first.id, false, "Failed").pendingShareDraft)

        val stateWhileSaving = VaultUiState(pendingShareDraft = first)
        assertEquals(null, stateWhileSaving.finishPendingShareSave(first.id, true, null).pendingShareDraft)
        assertEquals(
            first.copy(isSaving = false, errorMessage = "Failed"),
            stateWhileSaving.finishPendingShareSave(first.id, false, "Failed").pendingShareDraft
        )
    }

    @Test
    fun backupScopeLabelsAndSizeLimitErrorMappingMatchUpgradeSpec() {
        assertEquals(
            listOf(
                "All vault data",
                "Notes, passwords & links",
                "Notes only",
                "Passwords only",
                "Photos & videos only",
                "Documents only"
            ),
            BackupExportScope.values().map { it.label }
        )

        val sizeLimitMsg = VaultErrorMapper.mapBackupExportError(IllegalStateException("Backup exceeds 2 GiB limit"))
        assertTrue(sizeLimitMsg.contains("2 GiB", ignoreCase = true))
        assertTrue(sizeLimitMsg.contains("smaller", ignoreCase = true))

        val diskSpaceMsg = VaultErrorMapper.mapBackupExportError(java.io.IOException("ENOSPC: no space left on device"))
        assertEquals("Not enough storage to complete the backup.", diskSpaceMsg)
    }

    @Test
    fun uniqueExportDisplayNameAvoidsSilentOverwrite() {
        val existing = mutableSetOf("photo.jpg", "photo (1).jpg", "README")
        assertEquals("photo (2).jpg", VaultExportHelper.buildUniqueExportDisplayName("photo.jpg", existing))
        assertEquals("README (1)", VaultExportHelper.buildUniqueExportDisplayName("README", existing))
        assertEquals("fresh.pdf", VaultExportHelper.buildUniqueExportDisplayName("fresh.pdf", existing))
    }

    @Test
    fun resolveExportDisplayNamePrefersOriginalFilenameSanitizesAndAddsExtension() {
        assertEquals(
            "vacation_2026.jpg",
            VaultExportHelper.resolveExportDisplayName(
                originalFileName = "vacation:2026.jpg",
                title = "ignored_title",
                mimeType = "image/jpeg",
                fallbackBase = "vault_photo"
            )
        )
        assertEquals(
            "My Report 2026.pdf",
            VaultExportHelper.resolveExportDisplayName(
                originalFileName = "",
                title = "My Report 2026",
                mimeType = "application/pdf",
                fallbackBase = "vault_document"
            )
        )
        assertEquals(
            "vault_video.mp4",
            VaultExportHelper.resolveExportDisplayName(
                originalFileName = "///",
                title = "...",
                mimeType = "video/mp4",
                fallbackBase = "vault_video"
            )
        )
    }

    @Test
    fun selectionModeClearsOnNavigationAndLockAndBulkDeleteRespectsTrashAndSession() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val filesDir = tempFolder.newFolder("upg_files")
        val cacheDir = tempFolder.newFolder("upg_cache")
        val sessionManager = VaultSessionManager()
        val repository = VaultRepository(InMemoryVaultDao(), sessionManager, filesDir, cacheDir)
        val realSession = sessionManager.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x42 }, false)

        val note1 = NoteRecord(id = "n1", title = "Keep", body = "Keep body")
        val note2 = NoteRecord(id = "n2", title = "Trash Me", body = "Body 2")
        val link1 = SecureLinkRecord(id = "l1", title = "Link 1", url = "https://example.com")
        repository.saveItem(note1, expectedSessionId = realSession.sessionId)
        repository.saveItem(note2, expectedSessionId = realSession.sessionId)
        repository.saveItem(link1, expectedSessionId = realSession.sessionId)

        val vm = VaultViewModel(
            context = context,
            repository = repository,
            sessionManager = sessionManager,
            preferencesRepository = AppPreferencesRepository(context),
            clipboardManager = SensitiveClipboardManager(context),
            otaUpdateManager = OtaUpdateManager(context = context),
            googleDriveSyncManager = GoogleDriveSyncManager()
        )
        // Pump main looper until initial loadActiveVaultItems() populates notes
        val loadDeadline = System.currentTimeMillis() + 5000
        while (vm.uiState.value.notes.none { it.id == "n2" } && System.currentTimeMillis() < loadDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue("Notes must be loaded before selection", vm.uiState.value.notes.any { it.id == "n2" })

        vm.enterSelectionMode(SelectionScope.NOTES, "n2")
        assertEquals(SelectionScope.NOTES, vm.uiState.value.selectionScope)
        assertEquals(setOf("n2"), vm.uiState.value.selectedIds)

        // Switching tab clears selection
        vm.navigateToTab(PrimaryTab.MEDIA)
        assertEquals(SelectionScope.NONE, vm.uiState.value.selectionScope)
        assertTrue(vm.uiState.value.selectedIds.isEmpty())

        // Re-select and move note2 to Trash
        vm.enterSelectionMode(SelectionScope.NOTES, "n2")
        val latch = CountDownLatch(1)
        var deletedCount = 0
        var failedCount = 0
        vm.deleteSelectedItems(SelectionScope.NOTES, listOf("n2"), permanent = false) { d, f, _ ->
            deletedCount = d
            failedCount = f
            latch.countDown()
        }
        val deadline = System.currentTimeMillis() + 5000
        while (latch.count > 0 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue(latch.await(1, TimeUnit.SECONDS))
        assertEquals(1, deletedCount)
        assertEquals(0, failedCount)
        assertEquals(SelectionScope.NONE, vm.uiState.value.selectionScope)

        val itemsAfterTrash = repository.getAllItemsForActiveSlot(realSession.sessionId)
        val n1After = itemsAfterTrash.filterIsInstance<NoteRecord>().first { it.id == "n1" }
        val n2After = itemsAfterTrash.filterIsInstance<NoteRecord>().first { it.id == "n2" }
        assertEquals(false, n1After.isTrashed)
        assertEquals(true, n2After.isTrashed)
        assertTrue(itemsAfterTrash.any { it.id == "l1" })

        // Stale permanent delete targeting live note n1 must be rejected
        vm.enterSelectionMode(SelectionScope.NOTES, "n1")
        val staleLatch = CountDownLatch(1)
        var staleDeleted = -1
        var staleFailed = -1
        vm.deleteSelectedItems(SelectionScope.NOTES, listOf("n1"), permanent = true) { d, f, _ ->
            staleDeleted = d
            staleFailed = f
            staleLatch.countDown()
        }
        val staleDeadline = System.currentTimeMillis() + 5000
        while (staleLatch.count > 0 && System.currentTimeMillis() < staleDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue(staleLatch.await(1, TimeUnit.SECONDS))
        assertEquals(0, staleDeleted)
        assertEquals(1, staleFailed)
        assertTrue(repository.getAllItemsForActiveSlot(realSession.sessionId).any { it.id == "n1" })
    }

    @Test
    fun repositoryTrashDeleteEnforcesPersistedTrashTypeSessionAndCorruptCheck() = runBlocking {
        val dao = InMemoryVaultDao()
        val filesDir = tempFolder.newFolder("repo_trash_files")
        val cacheDir = tempFolder.newFolder("repo_trash_cache")
        val sessionManager = VaultSessionManager()
        val repository = VaultRepository(dao, sessionManager, filesDir, cacheDir)
        val session = sessionManager.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x33 }, false)

        val trashedNote = NoteRecord(id = "tn1", title = "Trashed Note", body = "b1", isTrashed = true)
        val liveNote = NoteRecord(id = "ln1", title = "Live Note", body = "b2", isTrashed = false)
        val trashedCred = CredentialRecord(id = "tc1", serviceName = "Trashed Cred", username = "u", password = "p", isTrashed = true)
        val liveCred = CredentialRecord(id = "lc1", serviceName = "Live Cred", username = "u", password = "p", isTrashed = false)

        repository.saveItem(trashedNote, expectedSessionId = session.sessionId)
        repository.saveItem(liveNote, expectedSessionId = session.sessionId)
        repository.saveItem(trashedCred, expectedSessionId = session.sessionId)
        repository.saveItem(liveCred, expectedSessionId = session.sessionId)

        // Live/restored note and credential must be rejected
        assertFalse(repository.deleteTrashedNoteOrCredential("ln1", NoteRecord::class, session.sessionId))
        assertFalse(repository.deleteTrashedNoteOrCredential("lc1", CredentialRecord::class, session.sessionId))

        // Wrong-type and missing records must be rejected
        assertFalse(repository.deleteTrashedNoteOrCredential("tc1", NoteRecord::class, session.sessionId))
        assertFalse(repository.deleteTrashedNoteOrCredential("tn1", CredentialRecord::class, session.sessionId))
        assertFalse(repository.deleteTrashedNoteOrCredential("missing-id", NoteRecord::class, session.sessionId))

        // Stale session must throw
        var staleThrown = false
        try {
            repository.deleteTrashedNoteOrCredential("tn1", NoteRecord::class, session.sessionId + 99L)
        } catch (_: IllegalStateException) {
            staleThrown = true
        }
        assertTrue(staleThrown)

        // Unreadable/tampered ciphertext must be rejected without deleting
        val rawTrashed = dao.getRecordById(VaultSessionManager.REAL_SLOT, "tn1")!!
        val tampered = rawTrashed.copy(ciphertext = rawTrashed.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() })
        dao.upsertRecord(tampered)
        assertFalse(repository.deleteTrashedNoteOrCredential("tn1", NoteRecord::class, session.sessionId))
        assertTrue(dao.getRecordById(VaultSessionManager.REAL_SLOT, "tn1") != null)

        // Re-save valid trashed note & delete valid trashed note and credential
        repository.saveItem(trashedNote, expectedSessionId = session.sessionId)
        assertTrue(repository.deleteTrashedNoteOrCredential("tn1", NoteRecord::class, session.sessionId))
        assertTrue(repository.deleteTrashedNoteOrCredential("tc1", CredentialRecord::class, session.sessionId))

        val remaining = repository.getAllItemsForActiveSlot(session.sessionId).map { it.id }.toSet()
        assertEquals(setOf("ln1", "lc1"), remaining)
    }

    @Test
    fun bulkDeleteFromTrashSkipsRecordRestoredInRepositoryBeforeExecution() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dao = InMemoryVaultDao()
        val filesDir = tempFolder.newFolder("bulk_restore_files")
        val cacheDir = tempFolder.newFolder("bulk_restore_cache")
        val sessionManager = VaultSessionManager()
        val repository = VaultRepository(dao, sessionManager, filesDir, cacheDir)
        val session = sessionManager.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x55 }, false)

        val trashedCred = CredentialRecord(id = "c-trashed", serviceName = "Svc", username = "u", password = "p", isTrashed = true)
        val restoredCred = CredentialRecord(id = "c-restored", serviceName = "Svc2", username = "u2", password = "p2", isTrashed = true)
        repository.saveItem(trashedCred, expectedSessionId = session.sessionId)
        repository.saveItem(restoredCred, expectedSessionId = session.sessionId)

        val vm = VaultViewModel(
            context = context,
            repository = repository,
            sessionManager = sessionManager,
            preferencesRepository = AppPreferencesRepository(context),
            clipboardManager = SensitiveClipboardManager(context),
            otaUpdateManager = OtaUpdateManager(context = context),
            googleDriveSyncManager = GoogleDriveSyncManager()
        )
        val loadDeadline = System.currentTimeMillis() + 5000
        while (vm.uiState.value.credentials.size < 2 && System.currentTimeMillis() < loadDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        // Simulate c-restored being restored in DB while UI still holds stale selection
        vm.enterSelectionMode(SelectionScope.PASSWORDS, "c-trashed")
        vm.toggleSelection(SelectionScope.PASSWORDS, "c-restored")
        assertTrue(repository.restoreTrashedRecord(restoredCred.id, CredentialRecord::class, session.sessionId))
        assertFalse(repository.restoreTrashedRecord(restoredCred.id, CredentialRecord::class, session.sessionId))
        assertFalse(repository.restoreTrashedRecord(trashedCred.id, NoteRecord::class, session.sessionId))

        val latch = CountDownLatch(1)
        var deletedCount = -1
        var failedCount = -1
        vm.deleteSelectedItems(SelectionScope.PASSWORDS, listOf("c-trashed", "c-restored"), permanent = true) { d, f, _ ->
            deletedCount = d
            failedCount = f
            latch.countDown()
        }
        val deadline = System.currentTimeMillis() + 5000
        while (latch.count > 0 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue(latch.await(1, TimeUnit.SECONDS))
        assertEquals(1, deletedCount)
        assertEquals(1, failedCount)

        val remainingIds = repository.getAllItemsForActiveSlot(session.sessionId).map { it.id }
        assertEquals(listOf("c-restored"), remainingIds)
    }
}
