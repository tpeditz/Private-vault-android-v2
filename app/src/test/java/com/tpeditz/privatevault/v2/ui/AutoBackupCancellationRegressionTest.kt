package com.tpeditz.privatevault.v2.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tpeditz.privatevault.v2.data.AppPreferencesRepository
import com.tpeditz.privatevault.v2.data.InMemoryVaultDao
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.ota.OtaUpdateManager
import com.tpeditz.privatevault.v2.security.SensitiveClipboardManager
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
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
class AutoBackupCancellationRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createViewModel(sessionManager: VaultSessionManager): VaultViewModel {
        val context: Context = ApplicationProvider.getApplicationContext()
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val repository = VaultRepository(InMemoryVaultDao(), sessionManager, filesDir, cacheDir)
        val prefs = AppPreferencesRepository(context)
        val clipboard = SensitiveClipboardManager(context)
        val otaManager = OtaUpdateManager(context = context)
        return VaultViewModel(
            context = context,
            repository = repository,
            sessionManager = sessionManager,
            preferencesRepository = prefs,
            clipboardManager = clipboard,
            otaUpdateManager = otaManager,
            googleDriveSyncManager = GoogleDriveSyncManager()
        )
    }

    @Test
    fun configureAutomaticCloudBackupWipesCredentialsOnFailureAndCompletesHonestly() {
        val sessionManager = VaultSessionManager()
        sessionManager.openSession(VaultSessionManager.REAL_SLOT, ByteArray(32) { 0x11 }, false)
        val vm = createViewModel(sessionManager)

        val secret = "TestRecoveryPass123!".toCharArray()
        val latch = CountDownLatch(1)
        var successResult = true
        var messageResult: String? = null

        vm.configureAutomaticCloudBackup(
            enabled = true,
            recoveryPasswordChars = secret
        ) { success, message ->
            successResult = success
            messageResult = message
            latch.countDown()
        }

        // Pump main looper until IO coroutine posts completion to Dispatchers.Main
        val deadline = System.currentTimeMillis() + 5000
        while (latch.count > 0 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue("onComplete must be invoked", latch.await(1, TimeUnit.SECONDS))
        assertFalse("Enabling without connected Google account must not report success", successResult)
        assertEquals("Connect a Google account first.", messageResult)
        assertTrue("Recovery password buffer must be wiped in finally", secret.all { it == '\u0000' })
        assertFalse(vm.uiState.value.autoCloudBackupEnabled)
    }
}
