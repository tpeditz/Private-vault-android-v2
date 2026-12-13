package com.tpeditz.privatevault.v2.ui

import com.tpeditz.privatevault.v2.data.AuthenticatorRecord
import com.tpeditz.privatevault.v2.data.BackupPayload
import com.tpeditz.privatevault.v2.data.CloudBackupFrequency
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.data.DocumentRecord
import com.tpeditz.privatevault.v2.data.MediaRecord
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.SecureLinkRecord
import com.tpeditz.privatevault.v2.data.ThemePreference
import com.tpeditz.privatevault.v2.data.VaultAlbumRecord
import com.tpeditz.privatevault.v2.data.VaultFolder
import com.tpeditz.privatevault.v2.security.OfflinePasswordStrengthEstimator

enum class SelectionScope {
    NONE,
    NOTES,
    PASSWORDS,
    PHOTOS_VIDEOS,
    DOCUMENTS,
    SECURE_LINKS
}

data class BulkProgressState(
    val title: String,
    val current: Int,
    val total: Int
)

data class FeedbackSubmissionResult(
    val id: Long,
    val isSuccess: Boolean,
    val message: String
)

data class PrivacyHealthMetrics(
    val totalItemsCount: Int = 0,
    val averagePasswordScore: Int = 0,
    val weakPasswordsCount: Int = 0,
    val reusedPasswordsCount: Int = 0,
    val lastFullLocalMs: Long = 0L,
    val lastPartialLocalMs: Long = 0L,
    val lastLocalBackupEpochMs: Long = 0L,
    val lastCloudBackupEpochMs: Long = 0L,
    val isAutoBackupEnabled: Boolean = false,
    val isBiometricEnabled: Boolean = false,
    val isScreenshotProtected: Boolean = true,
    val autoLockTimeoutSeconds: Int = 60,
    val isUpdateAvailable: Boolean = false
)

data class VaultUiState(
    val isVaultInitialized: Boolean = false,
    val isUnlocked: Boolean = false,
    val activeSlotId: Int? = null,
    val isDecoyPolicyConfigured: Boolean = false,
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val currentTab: PrimaryTab = PrimaryTab.HOME,
    val currentSecondary: SecondaryDestination = SecondaryDestination.None,
    val corruptedRecordsCount: Int = 0,

    // Collections for currently unlocked active slot
    val notes: List<NoteRecord> = emptyList(),
    val credentials: List<CredentialRecord> = emptyList(),
    val media: List<MediaRecord> = emptyList(),
    val documents: List<DocumentRecord> = emptyList(),
    val secureLinks: List<SecureLinkRecord> = emptyList(),
    val folders: List<VaultFolder> = emptyList(),
    val albums: List<VaultAlbumRecord> = emptyList(),
    val authenticators: List<AuthenticatorRecord> = emptyList(),

    // Search and Scoped Filters
    val searchQuery: String = "",
    val selectedFolderId: String? = null,
    val selectedCategory: String? = null,
    val filterFavoritesOnly: Boolean = false,
    val filterArchivedOnly: Boolean = false,
    val filterTrashOnly: Boolean = false,
    val filterWeakPasswordsOnly: Boolean = false,
    val filterReusedPasswordsOnly: Boolean = false,

    // Tools & TOTP
    val totpRemainingSeconds: Int = 30,
    val totpEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    val clipboardCountdownSeconds: Int? = null,

    // Privacy Dashboard Metrics
    val privacyMetrics: PrivacyHealthMetrics = PrivacyHealthMetrics(),

    // Security and Appearance Preferences
    val screenshotProtectionEnabled: Boolean = true,
    val lockOnScreenOff: Boolean = true,
    val autoLockTimeoutSeconds: Int = 60,
    val clipboardTtlSeconds: Int = 30,
    val isBiometricsConfigured: Boolean = false,
    val isBiometricSupported: Boolean = true,
    val lockoutRemainingSeconds: Int = 0,

    // Cloud Backup & Scheduling State
    val connectedGoogleEmail: String = "",
    val autoCloudBackupEnabled: Boolean = false,
    val cloudBackupFrequency: CloudBackupFrequency = CloudBackupFrequency.WEEKLY,
    val cloudBackupWifiOnly: Boolean = true,
    val autoCloudBackupKeyConfigured: Boolean = false,
    val isCloudRecoveryPasswordLegacyShort: Boolean = false,
    val lastCloudBackupStatusMessage: String? = null,
    val lastCloudBackupEpochMs: Long = 0L,

    // OTA State
    val automaticOtaCheckEnabled: Boolean = true,
    val lastOtaCheckEpochMs: Long = 0L,
    val betaChannelOptIn: Boolean = false,
    val betaEnrollmentAllowed: Boolean = false,
    val onlineMaintenanceActive: Boolean = false,
    val otaCheckIntervalHours: Int = 12,
    val lastPolicySyncEpochMs: Long = 0L,
    val activeAnnouncements: List<com.tpeditz.privatevault.v2.policy.AnnouncementRecord> = emptyList(),
    val activeDialogAnnouncement: com.tpeditz.privatevault.v2.policy.AnnouncementRecord? = null,
    val feedbackState: com.tpeditz.privatevault.v2.policy.PolicyFeedbackState =
        com.tpeditz.privatevault.v2.policy.PolicyFeedbackState(
            isSupportedByBuild = com.tpeditz.privatevault.v2.BuildConfig.FEEDBACK_SUBMISSION_ENABLED,
            isEnabledByServer = false,
            isMaintenanceActive = false
        ),
    val isSubmittingFeedback: Boolean = false,
    val feedbackSubmissionResult: FeedbackSubmissionResult? = null,

    // Incoming Share-to-Vault State (in-memory only; never persisted to saved instance state)
    val pendingShareDraft: PendingShareDraft? = null,

    // Dialogs and feedback
    val activeSnackbarMessage: String? = null,
    val activeErrorMessage: String? = null,
    val pendingRestorePayload: BackupPayload? = null,
    val pendingRestoreError: VaultErrorMapper.FriendlyRestoreError? = null,
    val isLoading: Boolean = false,
    val backupProgressRatio: Float? = null,
    val backupStatusMessage: String? = null,
    val selectionScope: SelectionScope = SelectionScope.NONE,
    val selectedIds: Set<String> = emptySet(),
    val selectionSessionId: Long? = null,
    val bulkProgress: BulkProgressState? = null
)

data class PendingShareDraft(
    val id: Long,
    val saveAsLink: Boolean,
    val title: String,
    val content: String,
    val errorMessage: String? = null,
    val isSaving: Boolean = false
)

internal fun VaultUiState.finishPendingShareSave(draftId: Long, saved: Boolean, error: String?): VaultUiState {
    val draft = pendingShareDraft?.takeIf { it.id == draftId } ?: return this
    return copy(pendingShareDraft = if (saved) null else draft.copy(isSaving = false, errorMessage = error))
}
