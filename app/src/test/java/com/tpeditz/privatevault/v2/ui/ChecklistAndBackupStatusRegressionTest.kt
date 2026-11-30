package com.tpeditz.privatevault.v2.ui

import androidx.work.ListenableWorker
import com.tpeditz.privatevault.v2.data.ChecklistEntry
import com.tpeditz.privatevault.v2.data.InMemoryVaultDao
import com.tpeditz.privatevault.v2.data.NoteBodyFormat
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.CloudBackupWorker
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ChecklistAndBackupStatusRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rapidOverlappingChecklistTogglesPersistFinalStateWithoutDropsOrDupes() = runBlocking {
        val dao = InMemoryVaultDao()
        val sessionManager = VaultSessionManager()
        val session = sessionManager.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x42 }, false)
        val repository = VaultRepository(
            dao = dao,
            sessionManager = sessionManager,
            filesDir = tempFolder.newFolder("files_cl"),
            cacheDir = tempFolder.newFolder("cache_cl")
        )

        val entries = (1..5).map { idx ->
            ChecklistEntry(id = "item-$idx", text = "Task $idx", isChecked = false)
        }
        var workingNote = NoteRecord(
            id = "checklist-note-1",
            title = "Grocery",
            body = "",
            format = NoteBodyFormat.CHECKLIST,
            checklistItems = entries
        )
        repository.saveItem(workingNote, expectedSessionId = session.sessionId)

        val coordinator = ChecklistSaveCoordinator(
            persistNote = { note, expectedSid ->
                // Introduce artificial IO delay so taps overlap while saves are in-flight.
                delay(15)
                repository.saveItem(note, expectedSessionId = expectedSid)
            },
            isSessionValid = { expectedSid -> sessionManager.getCurrentSessionId() == expectedSid }
        )

        // Rapidly toggle all 5 checklist items before earlier saves finish.
        val jobs = (1..5).map { idx ->
            workingNote = workingNote.copy(
                checklistItems = workingNote.checklistItems.map { item ->
                    if (item.id == "item-$idx") item.copy(isChecked = true) else item
                },
                updatedAtEpochMs = System.currentTimeMillis()
            )
            coordinator.stageChecklistToggle(workingNote)
            async { coordinator.flushStagedChecklistToggle(workingNote.id, session.sessionId) }
        }
        val results = jobs.awaitAll()
        assertTrue("At least one flush must report true when note state is persisted", results.any { it })

        val savedNotes = repository.getAllItemsForActiveSlot(session.sessionId).filterIsInstance<NoteRecord>()
        assertEquals(1, savedNotes.size)
        val reloaded = savedNotes.single()
        assertEquals(5, reloaded.checklistItems.size)
        assertTrue(reloaded.checklistItems.all { it.isChecked })

        // Verify vault-lock session cleanup purges queued pending checklist state cleanly (NEW-16).
        coordinator.stageChecklistToggle(reloaded.copy(title = "Transient Pending Edit"))
        assertTrue(coordinator.hasPendingToggles(reloaded.id))
        coordinator.clearSessionState()
        assertTrue(!coordinator.hasPendingToggles(reloaded.id))
    }

    @Test
    fun cloudBackupWorkerPreservesStagingFailureInsteadOfOverwritingWithWaitingForUnlock() {
        val diskFullMsg = CloudBackupWorker.classifyStagingExceptionMessage(IOException("No space left on device (ENOSPC)"))
        assertEquals("Not enough storage space to prepare backup", diskFullMsg)

        val (diskStatus, diskResult) = CloudBackupWorker.resolveNoSnapshotOutcome(
            stagingFailureMessage = diskFullMsg,
            stagingRetryable = true,
            isBackupDue = true,
            hasRecoveryKey = true
        )
        assertEquals("Not enough storage space to prepare backup", diskStatus)
        assertEquals(ListenableWorker.Result.retry(), diskResult)

        val genericMsg = CloudBackupWorker.classifyStagingExceptionMessage(IllegalStateException("IO pipe broken"))
        assertEquals("Could not prepare encrypted backup — will retry", genericMsg)

        val (missingKeyStatus, missingKeyResult) = CloudBackupWorker.resolveNoSnapshotOutcome(
            stagingFailureMessage = null,
            stagingRetryable = false,
            isBackupDue = true,
            hasRecoveryKey = false
        )
        assertEquals("Setup incomplete — set an automatic backup password", missingKeyStatus)
        assertEquals(ListenableWorker.Result.success(), missingKeyResult)

        val (waitingStatus, waitingResult) = CloudBackupWorker.resolveNoSnapshotOutcome(
            stagingFailureMessage = null,
            stagingRetryable = false,
            isBackupDue = true,
            hasRecoveryKey = true
        )
        assertEquals("Waiting for vault unlock to prepare backup", waitingStatus)
        assertEquals(ListenableWorker.Result.success(), waitingResult)
    }

    @Test
    fun googleDriveSyncManagerSanitizesRawHttpAndNetworkExceptions() = runBlocking {
        val rawStatusClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Internal Upstream Stacktrace Secret")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val mgr = GoogleDriveSyncManager(rawStatusClient)
        val err = mgr.uploadBackupSnapshot("token-1", ByteArray(32) { 1 }, "test.pvault")
        assertTrue(err is GoogleDriveSyncManager.SyncResult.Error)
        val msg = (err as GoogleDriveSyncManager.SyncResult.Error).message
        assertEquals("Google Drive is temporarily unavailable. Please try again.", msg)
        assertTrue(!msg.contains("Secret"))
        assertTrue(!msg.contains("503"))
    }
}
