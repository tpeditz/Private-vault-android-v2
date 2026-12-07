package com.tpeditz.privatevault.v2.data

import com.tpeditz.privatevault.v2.policy.SupabaseFeedbackClient
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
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

class SharedSaveAndCancellationRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sessionPinnedSaveRejectsWrongOrLockedSessionAndPreservesAuthorizedSave() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val dao = InMemoryVaultDao()
        val sessionManager = VaultSessionManager()
        val repository = VaultRepository(dao, sessionManager, filesDir, cacheDir)

        val realSession = sessionManager.openSession(
            VaultSessionManager.REAL_SLOT,
            ByteArray(32) { 0x21 },
            false
        )
        val note = NoteRecord(
            id = "shared-note-1",
            title = "Shared Note",
            body = "Authorized content",
            category = "Shared"
        )
        repository.saveItem(note, expectedSessionId = realSession.sessionId)
        assertEquals(1, repository.getAllItemsForActiveSlot(realSession.sessionId).size)

        // Switching to decoy/new session invalidates the old session ID; stale save must fail.
        sessionManager.lockNow()
        val decoySession = sessionManager.openSession(
            VaultSessionManager.DECOY_SLOT,
            ByteArray(32) { 0x33 },
            false
        )
        var failedOnStaleSession = false
        try {
            repository.saveItem(
                SecureLinkRecord(id = "shared-link-1", title = "Stale Link", url = "https://example.com"),
                expectedSessionId = realSession.sessionId
            )
        } catch (_: IllegalArgumentException) {
            failedOnStaleSession = true
        } catch (_: IllegalStateException) {
            failedOnStaleSession = true
        }
        assertTrue("Save pinned to old session must reject when session changed", failedOnStaleSession)
        assertEquals(0, repository.getAllItemsForActiveSlot(decoySession.sessionId).size)
    }

    @Test
    fun intentionalCancellationPropagatesWithoutConvertingToFailure() = runBlocking {
        val job = async {
            throw CancellationException("User cancelled operation")
        }
        job.cancel()
        var propagated = false
        try {
            job.await()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue("CancellationException must propagate cleanly", propagated)
    }

    @Test
    fun googleDriveSyncManagerPropagatesCancellationAndMapsNetworkFailures() = runBlocking {
        // 1. CancellationException propagates out of downloadBackupSnapshot & deleteSnapshot
        val cancellingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw CancellationException("Coroutine cancelled") })
            .build()
        val cancellingSync = GoogleDriveSyncManager(client = cancellingClient)

        var downloadCancelled = false
        try {
            cancellingSync.downloadBackupSnapshot("token-123", "file-1")
        } catch (_: CancellationException) {
            downloadCancelled = true
        }
        assertTrue("downloadBackupSnapshot must rethrow CancellationException", downloadCancelled)

        var deleteCancelled = false
        try {
            cancellingSync.deleteCloudBackup("token-123", "file-1")
        } catch (_: CancellationException) {
            deleteCancelled = true
        }
        assertTrue("deleteCloudBackup must rethrow CancellationException", deleteCancelled)

        // 2. Ordinary IOException maps to SyncResult.Error
        val failingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("Offline") })
            .build()
        val failingSync = GoogleDriveSyncManager(client = failingClient)
        val errRes = failingSync.downloadBackupSnapshot("token-123", "file-1")
        assertTrue("IOException must return SyncResult.Error", errRes is GoogleDriveSyncManager.SyncResult.Error)

        // 3. Normal 200 OK succeeds
        val okClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("encrypted-payload".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            })
            .build()
        val okSync = GoogleDriveSyncManager(client = okClient)
        val okRes = okSync.downloadBackupSnapshot("token-123", "file-1")
        assertTrue("200 OK must return SyncResult.Success", okRes is GoogleDriveSyncManager.SyncResult.Success)
    }

    @Test
    fun supabaseFeedbackClientPropagatesCancellationAndDistinguishesOutcomes() = runBlocking {
        // 1. Coroutine cancellation propagates instead of converting to NetworkError
        val cancellingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw CancellationException("Cancelled") })
            .build()
        val cancellingFeedback = SupabaseFeedbackClient(
            supabaseUrl = "https://example.supabase.co",
            publishableKey = "sb_publishable_test_key",
            buildFeedbackEnabled = true,
            client = cancellingClient
        )
        var cancelled = false
        try {
            cancellingFeedback.submitFeedback("bug", "App crash details", null, consentChecked = true)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("submitFeedback must rethrow CancellationException", cancelled)

        // 2. Ordinary IOException returns NetworkError
        val failingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("Timeout") })
            .build()
        val failingFeedback = SupabaseFeedbackClient(
            supabaseUrl = "https://example.supabase.co",
            publishableKey = "sb_publishable_test_key",
            buildFeedbackEnabled = true,
            client = failingClient
        )
        val netErr = failingFeedback.submitFeedback("bug", "App crash details", null, consentChecked = true)
        assertTrue("IOException must return NetworkError", netErr is SupabaseFeedbackClient.SubmitResult.NetworkError)

        // 3. Normal 200 OK returns Accepted
        val okClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"accepted":true,"feedback_id":"550e8400-e29b-41d4-a716-446655440000"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
        val okFeedback = SupabaseFeedbackClient(
            supabaseUrl = "https://example.supabase.co",
            publishableKey = "sb_publishable_test_key",
            buildFeedbackEnabled = true,
            client = okClient
        )
        val accepted = okFeedback.submitFeedback("bug", "App crash details", null, consentChecked = true)
        assertEquals(SupabaseFeedbackClient.SubmitResult.Accepted("550e8400-e29b-41d4-a716-446655440000"), accepted)
    }
}
