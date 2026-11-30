package com.tpeditz.privatevault.v2.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.tpeditz.privatevault.v2.PrivateVaultApplication
import com.tpeditz.privatevault.v2.data.AppPreferencesRepository
import com.tpeditz.privatevault.v2.data.CloudBackupFrequency
import com.tpeditz.privatevault.v2.data.CorruptedVaultRecordsException
import com.tpeditz.privatevault.v2.security.SafeVaultLogger
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Background WorkManager worker for scheduled, opt-in Google Drive encrypted snapshots.
 *
 * Security & Coordination Guarantees:
 * - Never invents transient/unrecoverable passwords.
 * - Never bypasses session locks or decrypts vault records while the vault is locked.
 * - Uses immutable snapshot acquisition + SHA-256 verification before upload and only
 *   removes the specific snapshot ID that finished uploading cleanly.
 */
class CloudBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = AppPreferencesRepository(applicationContext)
        val isEnabled = prefs.autoCloudBackupEnabled.first()
        if (!isEnabled) {
            CloudBackupScheduler.cancelAllCloudWork(applicationContext)
            CloudBackupScheduler.clearPendingSnapshots(applicationContext)
            return Result.success()
        }

        val expectedEmail = prefs.connectedGoogleAccount.first()
        if (expectedEmail.isBlank()) {
            SafeVaultLogger.w("CloudBackupWorker", "Google account not connected; halting automatic backup.")
            CloudBackupScheduler.cancelAllCloudWork(applicationContext)
            CloudBackupScheduler.clearPendingSnapshots(applicationContext)
            prefs.setAutoCloudBackupStatus("Not connected — connect Google account")
            return Result.success()
        }

        val lastCloudMs = prefs.lastCloudBackupEpochMs.first()
        val freq = prefs.cloudBackupFrequency.first()
        val intervalMs = when (freq) {
            CloudBackupFrequency.DAILY -> 24L * 60L * 60L * 1000L
            CloudBackupFrequency.WEEKLY -> 7L * 24L * 60L * 60L * 1000L
            CloudBackupFrequency.MONTHLY -> 30L * 24L * 60L * 60L * 1000L
        }
        val now = System.currentTimeMillis()

        val app = applicationContext as? PrivateVaultApplication
            ?: runCatching { PrivateVaultApplication.instance }.getOrNull()

        var stagedSnapshot = CloudBackupScheduler.acquireLatestReadySnapshot(applicationContext, expectedEmail)
        var stagingFailureMessage: String? = null
        var stagingRetryable = false

        // Only an active, non-wiped Real Slot session can prepare a new encrypted snapshot;
        // when locked or unauthenticated, the worker only uploads an already-staged encrypted snapshot.
        if (stagedSnapshot == null && app != null && (now - lastCloudMs >= intervalMs || lastCloudMs == 0L)) {
            val session = app.sessionManager.getActiveSession()
            val recoveryPwd = AutoCloudBackupKeyStore.readRecoveryPasswordForRealSession(applicationContext, session)
            if (session != null &&
                session.slotId == VaultSessionManager.REAL_SLOT &&
                !session.isWiped &&
                recoveryPwd != null
            ) {
                try {
                    val items = app.repository.getAllItemsForBackupOrThrow(session.sessionId)
                    CloudBackupScheduler.stageEncryptedSnapshot(
                        context = applicationContext,
                        accountEmail = expectedEmail
                    ) { fos ->
                        app.repository.createAuthoritativeStreamingBackup(
                            items = items,
                            backupPasswordChars = recoveryPwd,
                            outputStream = fos,
                            expectedSessionId = session.sessionId
                        )
                    }
                    stagedSnapshot = CloudBackupScheduler.acquireLatestReadySnapshot(applicationContext, expectedEmail)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CorruptedVaultRecordsException) {
                    SafeVaultLogger.e("CloudBackupWorker", "Aborted automatic backup because some vault items could not be read", e)
                    prefs.setAutoCloudBackupStatus("Some vault items could not be read — backup not created")
                    return Result.failure()
                } catch (e: Exception) {
                    SafeVaultLogger.e("CloudBackupWorker", "Failed staging automatic snapshot while unlocked", e)
                    stagingFailureMessage = classifyStagingExceptionMessage(e)
                    stagingRetryable = true
                } finally {
                    java.util.Arrays.fill(recoveryPwd, '\u0000')
                }
            }
        }

        if (stagedSnapshot == null) {
            val isDue = now - lastCloudMs >= intervalMs || lastCloudMs == 0L
            val hasKey = if (isDue && stagingFailureMessage == null) {
                AutoCloudBackupKeyStore.hasRecoveryPassword(applicationContext)
            } else {
                true
            }
            val (statusToPersist, result) = resolveNoSnapshotOutcome(
                stagingFailureMessage = stagingFailureMessage,
                stagingRetryable = stagingRetryable,
                isBackupDue = isDue,
                hasRecoveryKey = hasKey
            )
            if (statusToPersist != null) {
                prefs.setAutoCloudBackupStatus(statusToPersist)
            }
            return result
        }

        val activeSnapshotId = stagedSnapshot.meta.snapshotId
        try {
            val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(applicationContext, expectedEmail)
            val token = when (authState) {
                is GoogleDriveAuthHelper.DriveAuthState.Authorized -> authState.accessToken
                is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                    prefs.setAutoCloudBackupStatus("Reconnect your Google account to continue")
                    return Result.failure()
                }
                is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                    prefs.setAutoCloudBackupStatus(authState.userMessage)
                    return if (authState.requiresReconnect) Result.failure() else Result.retry()
                }
            }

            val syncManager = app?.googleDriveSyncManager ?: GoogleDriveSyncManager()
            prefs.setAutoCloudBackupStatus("Uploading encrypted backup...")

            val syncResult = syncManager.uploadBackupSnapshotFile(token, stagedSnapshot.file)
            return when (syncResult) {
                is GoogleDriveSyncManager.SyncResult.Success -> {
                    CloudBackupScheduler.completeUploadedSnapshot(applicationContext, activeSnapshotId)
                    val stillEnabled = prefs.autoCloudBackupEnabled.first()
                    val currentEmail = prefs.connectedGoogleAccount.first().trim()
                    if (stillEnabled && currentEmail.equals(expectedEmail.trim(), ignoreCase = true)) {
                        prefs.recordCloudBackup(System.currentTimeMillis())
                        prefs.setAutoCloudBackupStatus("Automatic backup completed")
                    }
                    SafeVaultLogger.i("CloudBackupWorker", "Scheduled cloud backup uploaded cleanly.")
                    Result.success()
                }
                is GoogleDriveSyncManager.SyncResult.Error -> {
                    if (syncResult.isAuthError) {
                        prefs.setAutoCloudBackupStatus("Reconnect your Google account to continue")
                        Result.failure()
                    } else {
                        prefs.setAutoCloudBackupStatus("Upload paused — will retry when connected")
                        Result.retry()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                CloudBackupScheduler.releaseUploadClaim(activeSnapshotId)
            }
        }
    }

    companion object {
        internal fun classifyStagingExceptionMessage(error: Throwable): String {
            val isSpace = error.message?.contains("space", ignoreCase = true) == true ||
                error.message?.contains("ENOSPC", ignoreCase = true) == true
            return if (isSpace) {
                "Not enough storage space to prepare backup"
            } else {
                "Could not prepare encrypted backup — will retry"
            }
        }

        internal fun resolveNoSnapshotOutcome(
            stagingFailureMessage: String?,
            stagingRetryable: Boolean,
            isBackupDue: Boolean,
            hasRecoveryKey: Boolean
        ): Pair<String?, Result> {
            if (stagingFailureMessage != null) {
                return stagingFailureMessage to if (stagingRetryable) Result.retry() else Result.failure()
            }
            if (!isBackupDue) {
                return null to Result.success()
            }
            val status = if (!hasRecoveryKey) {
                "Setup incomplete — set an automatic backup password"
            } else {
                "Waiting for vault unlock to prepare backup"
            }
            return status to Result.success()
        }
    }
}
