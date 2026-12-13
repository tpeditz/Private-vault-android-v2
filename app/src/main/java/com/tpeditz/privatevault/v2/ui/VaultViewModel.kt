package com.tpeditz.privatevault.v2.ui

import android.app.PendingIntent
import android.content.Context
import android.os.SystemClock
import com.tpeditz.privatevault.v2.BuildConfig
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tpeditz.privatevault.v2.data.AppPreferencesRepository
import com.tpeditz.privatevault.v2.data.AuthResult
import com.tpeditz.privatevault.v2.data.AuthenticatorRecord
import com.tpeditz.privatevault.v2.data.BackupExportScope
import com.tpeditz.privatevault.v2.data.BackupPayload
import com.tpeditz.privatevault.v2.data.CloudBackupFrequency
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.data.DocumentRecord
import com.tpeditz.privatevault.v2.data.EncryptedBackupV2Engine
import com.tpeditz.privatevault.v2.data.LegacyV1BackupReader
import com.tpeditz.privatevault.v2.data.MediaRecord
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.PasswordHistoryEntry
import com.tpeditz.privatevault.v2.data.PrivateVaultDatabase
import com.tpeditz.privatevault.v2.data.RestoreMode
import com.tpeditz.privatevault.v2.data.SecureLinkRecord
import com.tpeditz.privatevault.v2.data.StagedBackupRestore
import com.tpeditz.privatevault.v2.data.VaultAlbumRecord
import com.tpeditz.privatevault.v2.data.VaultFolder
import com.tpeditz.privatevault.v2.data.VaultItem
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.data.filterItemsForBackupScope
import com.tpeditz.privatevault.v2.ota.OtaState
import com.tpeditz.privatevault.v2.ota.OtaUpdateManager
import com.tpeditz.privatevault.v2.ota.isPendingInstallation
import com.tpeditz.privatevault.v2.policy.AllowlistedFeatureFlags
import com.tpeditz.privatevault.v2.policy.AnnouncementPresentation
import com.tpeditz.privatevault.v2.policy.AnnouncementRecord
import com.tpeditz.privatevault.v2.policy.AnnouncementRepeatMode
import com.tpeditz.privatevault.v2.policy.OtaPolicyScheduler
import com.tpeditz.privatevault.v2.policy.PolicyEvaluator
import com.tpeditz.privatevault.v2.policy.PolicyFeedbackState
import com.tpeditz.privatevault.v2.policy.PolicySyncResult
import com.tpeditz.privatevault.v2.policy.SupabaseFeedbackClient
import com.tpeditz.privatevault.v2.policy.TrustedControlPolicySnapshot
import com.tpeditz.privatevault.v2.security.BiometricKeystoreManager
import com.tpeditz.privatevault.v2.security.OfflinePasswordStrengthEstimator
import com.tpeditz.privatevault.v2.security.PasswordGeneratorEngine
import com.tpeditz.privatevault.v2.security.PasswordPolicy
import com.tpeditz.privatevault.v2.security.SafeVaultLogger
import com.tpeditz.privatevault.v2.security.SensitiveClipboardManager
import com.tpeditz.privatevault.v2.security.StreamingMediaCryptoEngine
import com.tpeditz.privatevault.v2.security.TotpEngine
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.AutoCloudBackupKeyStore
import com.tpeditz.privatevault.v2.sync.CloudBackupScheduler
import com.tpeditz.privatevault.v2.sync.GoogleDriveAuthHelper
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Arrays
import javax.crypto.Cipher

class VaultViewModel(
    private val context: Context,
    private val repository: VaultRepository,
    private val sessionManager: VaultSessionManager,
    private val preferencesRepository: AppPreferencesRepository,
    private val clipboardManager: SensitiveClipboardManager,
    val otaUpdateManager: OtaUpdateManager,
    val googleDriveSyncManager: GoogleDriveSyncManager,
    private val feedbackClient: SupabaseFeedbackClient = SupabaseFeedbackClient()
) : ViewModel() {

    private val editorDrafts = EditorDraftStore()
    private val _uiState = MutableStateFlow(VaultUiState())
    val uiState: StateFlow<VaultUiState> = _uiState.asStateFlow()

    val otaState = otaUpdateManager.otaState
    private var currentStagedRestore: StagedBackupRestore? = null
    private var totpTickerJob: Job? = null
    private var lockoutTickerJob: Job? = null
    private var activeBackupJob: Job? = null
    private var activeBulkJob: Job? = null
    private val bulkOpSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeBulkOpId: Long = 0L
    private var loadItemsJob: Job? = null
    @Volatile private var cachedAutoLockTimeoutSeconds: Int = 60
    @Volatile private var cachedLockOnScreenOff = true
    @Volatile private var isAppInForeground = false
    private var backgroundAutoLockJob: Job? = null
    private var activeRestoreJob: Job? = null
    private val backupOpSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeBackupOpId: Long = 0L
    private val restoreOpSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeRestoreOpId: Long = 0L
    private val cloudUploadOpSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeCloudUploadOpId: Long = 0L
    private val activeNoteSaveIds = java.util.Collections.synchronizedSet(HashSet<String>())
    private val checklistSaveCoordinator = ChecklistSaveCoordinator(
        persistNote = { note, expectedSid -> repository.saveItem(item = note, expectedSessionId = expectedSid) },
        isSessionValid = { expectedSid -> sessionManager.getCurrentSessionId() == expectedSid }
    )
    private var foregroundOtaJob: Job? = null
    private var installUpdateJob: Job? = null
    private var lastAutomaticOtaAttemptElapsed: Long? = null
    private var otaForeground = false
    private val _showPendingUpdateReminder = MutableStateFlow(true)
    val showPendingUpdateReminder: StateFlow<Boolean> = _showPendingUpdateReminder.asStateFlow()
    private val _policySnapshot = MutableStateFlow<TrustedControlPolicySnapshot?>(
        otaUpdateManager.currentCachedPolicySnapshot()
    )
    private val _sessionDismissedRepeatAnnouncementIds = MutableStateFlow<Set<String>>(emptySet())
    private var lastDismissedOnceAnnouncementIds: Set<String> = emptySet()
    private val feedbackSubmitInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val feedbackResultSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val shareDraftSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var submitFeedbackJob: Job? = null

    // Bounded volatile cache for decrypted media thumbnails (12 MiB max), strictly cleared and wiped on eviction, lock, or session change.
    private val thumbnailCacheLock = Any()
    private val decryptedThumbnailCache = object : android.util.LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: ByteArray, newValue: ByteArray?) {
            if (oldValue !== newValue) {
                Arrays.fill(oldValue, 0.toByte())
            }
        }
    }

    fun clearVolatileThumbnailCache() {
        synchronized(thumbnailCacheLock) {
            decryptedThumbnailCache.evictAll()
        }
    }


    init {
        // Collect session state
        var lastActiveSessionId: Long? = null
        viewModelScope.launch {
            sessionManager.sessionState.collect { session ->
                when (session) {
                    is VaultSessionManager.SessionState.Unlocked -> {
                        val isSwitchingFromPriorSession =
                            lastActiveSessionId != null && lastActiveSessionId != session.sessionId
                        val isSameRealPolicyRefresh =
                            isSwitchingFromPriorSession &&
                            session.slotId == VaultSessionManager.REAL_SLOT &&
                            session.refreshedFromSessionId == lastActiveSessionId
                        if (lastActiveSessionId != session.sessionId) {
                            editorDrafts.clear()
                            activeBulkJob?.cancel()
                            clearVolatileThumbnailCache()
                            loadItemsJob?.cancel()
                            _uiState.update { state ->
                                state.copy(
                                    currentSecondary = if (isSwitchingFromPriorSession && state.currentSecondary.isEditor()) SecondaryDestination.None else state.currentSecondary,
                                    notes = emptyList(),
                                    credentials = emptyList(),
                                    media = emptyList(),
                                    documents = emptyList(),
                                    secureLinks = emptyList(),
                                    folders = emptyList(),
                                    albums = emptyList(),
                                    authenticators = emptyList(),
                                    pendingShareDraft = if (isSwitchingFromPriorSession && !isSameRealPolicyRefresh) null else state.pendingShareDraft,
                                    connectedGoogleEmail = "",
                                    autoCloudBackupEnabled = false,
                                    autoCloudBackupKeyConfigured = false,
                                    isCloudRecoveryPasswordLegacyShort = false,
                                    lastCloudBackupEpochMs = 0L,
                                    lastCloudBackupStatusMessage = null,
                                    privacyMetrics = PrivacyHealthMetrics(),
                                    selectionScope = SelectionScope.NONE,
                                    selectedIds = emptySet(),
                                    selectionSessionId = null,
                                    bulkProgress = null
                                )
                            }
                        }
                        if (isSwitchingFromPriorSession) {
                            checklistSaveCoordinator.clearSessionState()
                            pendingAutoPrepareJob?.cancel()
                            cancelBackup()
                            cancelRestore()
                            clearPendingRestore()
                        }
                        lastActiveSessionId = session.sessionId
                        lockoutTickerJob?.cancel()
                        lockoutTickerJob = null
                        _uiState.update {
                            it.copy(
                                isUnlocked = true,
                                activeSlotId = session.slotId,
                                isDecoyPolicyConfigured = session.isDecoyConfiguredInRealVault,
                                lockoutRemainingSeconds = 0
                            )
                        }
                        loadActiveVaultItems()
                        refreshSystemSecurityStatus()
                        startTotpTicker()
                        refreshOtaOnForeground()
                    }
                    is VaultSessionManager.SessionState.Locked -> {
                        editorDrafts.clear()
                        val wasUnlocked = lastActiveSessionId != null
                        lastActiveSessionId = null
                        backgroundAutoLockJob?.cancel()
                        backgroundAutoLockJob = null
                        _sessionDismissedRepeatAnnouncementIds.value = emptySet()
                        checklistSaveCoordinator.clearSessionState()
                        pendingAutoPrepareJob?.cancel()
                        activeBulkJob?.cancel()
                        clearVolatileThumbnailCache()
                        loadItemsJob?.cancel()
                        cancelBackup()
                        cancelRestore()
                        clearPendingRestore()
                        totpTickerJob?.cancel()
                        totpTickerJob = null
                        clipboardManager.onLock()
                        _uiState.update { state ->
                            state.copy(
                                isUnlocked = false,
                                activeSlotId = null,
                                isDecoyPolicyConfigured = false,
                                privacyMetrics = PrivacyHealthMetrics(),
                                notes = emptyList(),
                                credentials = emptyList(),
                                media = emptyList(),
                                documents = emptyList(),
                                secureLinks = emptyList(),
                                folders = emptyList(),
                                albums = emptyList(),
                                authenticators = emptyList(),
                                searchQuery = "",
                                pendingShareDraft = if (wasUnlocked) null else state.pendingShareDraft,
                                feedbackSubmissionResult = if (wasUnlocked) null else state.feedbackSubmissionResult,
                                connectedGoogleEmail = "",
                                autoCloudBackupEnabled = false,
                                autoCloudBackupKeyConfigured = false,
                                isCloudRecoveryPasswordLegacyShort = false,
                                lastCloudBackupEpochMs = 0L,
                                lastCloudBackupStatusMessage = null,
                                currentSecondary = SecondaryDestination.None,
                                pendingRestorePayload = null,
                                pendingRestoreError = null,
                                corruptedRecordsCount = 0,
                                activeSnackbarMessage = null,
                                activeErrorMessage = null,
                                selectedFolderId = null,
                                selectedCategory = null,
                                filterFavoritesOnly = false,
                                filterArchivedOnly = false,
                                filterTrashOnly = false,
                                filterWeakPasswordsOnly = false,
                                filterReusedPasswordsOnly = false,
                                selectionScope = SelectionScope.NONE,
                                selectedIds = emptySet(),
                                selectionSessionId = null,
                                bulkProgress = null
                            )
                        }
                        refreshLockoutState()
                    }
                }
            }
        }

        // Collect canonical DataStore preferences so UI always matches persisted state
        viewModelScope.launch {
            preferencesRepository.themePreference.collect { theme ->
                _uiState.update { it.copy(themePreference = theme) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.screenshotProtectionEnabled.collect { enabled ->
                _uiState.update {
                    it.copy(
                        screenshotProtectionEnabled = enabled,
                        privacyMetrics = it.privacyMetrics.copy(isScreenshotProtected = enabled)
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.lockOnScreenOff.collect { enabled ->
                cachedLockOnScreenOff = enabled
                _uiState.update { it.copy(lockOnScreenOff = enabled) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.autoLockTimeoutSeconds.collect { sec ->
                cachedAutoLockTimeoutSeconds = sec
                _uiState.update {
                    it.copy(
                        autoLockTimeoutSeconds = sec,
                        privacyMetrics = it.privacyMetrics.copy(autoLockTimeoutSeconds = sec)
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.clipboardTtlSeconds.collect { ttl ->
                _uiState.update { it.copy(clipboardTtlSeconds = ttl) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.biometricUnlockEnabled.collect { enabled ->
                val actualEnrolled = enabled && BiometricKeystoreManager.hasKeystoreKey() &&
                    sessionManager.getActiveSlotIdOrNull() != VaultSessionManager.DECOY_SLOT
                _uiState.update {
                    it.copy(
                        isBiometricsConfigured = actualEnrolled,
                        privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = actualEnrolled)
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.autoCloudBackupEnabled.collect { enabled ->
                _uiState.update {
                    it.copy(
                        autoCloudBackupEnabled = enabled && realSessionId() != null,
                        privacyMetrics = it.privacyMetrics.copy(isAutoBackupEnabled = enabled && realSessionId() != null)
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.cloudBackupFrequency.collect { freq ->
                _uiState.update { it.copy(cloudBackupFrequency = freq) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.cloudBackupWifiOnly.collect { wifiOnly ->
                _uiState.update { it.copy(cloudBackupWifiOnly = wifiOnly) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.connectedGoogleAccount.collect { storedEmail ->
                val hasRecoveryPwd = AutoCloudBackupKeyStore.hasRecoveryPassword(context)
                val legacyShort = computeIsCloudRecoveryLegacyShort()
                _uiState.update {
                    it.copy(
                        connectedGoogleEmail = if (realSessionId() != null) storedEmail.trim() else "",
                        autoCloudBackupKeyConfigured = hasRecoveryPwd && realSessionId() != null,
                        isCloudRecoveryPasswordLegacyShort = legacyShort && realSessionId() != null
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.lastCloudBackupEpochMs.collect { epoch ->
                _uiState.update {
                    it.copy(
                        lastCloudBackupEpochMs = if (realSessionId() != null) epoch else 0L,
                        privacyMetrics = it.privacyMetrics.copy(lastCloudBackupEpochMs = if (realSessionId() != null) epoch else 0L)
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.localBackupDates.collect { (full, partial) ->
                _uiState.update { it.copy(privacyMetrics = it.privacyMetrics.copy(lastFullLocalMs = full, lastPartialLocalMs = partial)) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.lastLocalBackupEpochMs.collect { epoch ->
                _uiState.update {
                    it.copy(privacyMetrics = it.privacyMetrics.copy(lastLocalBackupEpochMs = epoch))
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.autoCloudBackupStatus.collect { status ->
                _uiState.update { it.copy(lastCloudBackupStatusMessage = if (realSessionId() != null) status.ifBlank { null } else null) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.automaticOtaCheckEnabled.collect { enabled ->
                _uiState.update { it.copy(automaticOtaCheckEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.lastOtaCheckEpochMs.collect { epoch ->
                _uiState.update { it.copy(lastOtaCheckEpochMs = epoch) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.betaChannelOptIn.collect { optIn ->
                _uiState.update { it.copy(betaChannelOptIn = optIn) }
                recomputeControlCenterPolicyUi()
            }
        }
        viewModelScope.launch {
            preferencesRepository.dismissedAnnouncementIds.collect { ids ->
                lastDismissedOnceAnnouncementIds = ids
                recomputeControlCenterPolicyUi()
            }
        }
        viewModelScope.launch {
            preferencesRepository.lastPolicySyncEpochMs.collect { epoch ->
                _uiState.update { it.copy(lastPolicySyncEpochMs = epoch) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.effectiveOtaCheckIntervalHours.collect { hours ->
                _uiState.update { it.copy(otaCheckIntervalHours = hours) }
            }
        }
        viewModelScope.launch {
            _policySnapshot.collect {
                recomputeControlCenterPolicyUi()
            }
        }
        viewModelScope.launch {
            otaUpdateManager.otaState.collect { ota ->
                val available = ota is OtaState.UpdateAvailable || ota is OtaState.ReadyToInstall || ota is OtaState.NeedsUnknownSourcesPermission
                _uiState.update {
                    it.copy(privacyMetrics = it.privacyMetrics.copy(isUpdateAvailable = available))
                }
            }
        }

        // Collect clipboard countdown
        viewModelScope.launch {
            clipboardManager.activeCountdownSeconds.collect { sec ->
                _uiState.update { it.copy(clipboardCountdownSeconds = sec) }
            }
        }

        // Check if vault is initialized and sync live Android system state
        viewModelScope.launch {
            val initialized = repository.isVaultInitialized()
            _uiState.update { it.copy(isVaultInitialized = initialized) }
            refreshSystemSecurityStatus()
        }
    }

    // ============================================================================================
    // Navigation & Tabs
    // ============================================================================================

    private fun SecondaryDestination.isEditor() = this is SecondaryDestination.NoteEditor ||
        this is SecondaryDestination.PasswordEditor || this is SecondaryDestination.LinkEditor

    internal fun currentEditor(route: SecondaryDestination): EditorDraft? {
        val state = _uiState.value
        val session = sessionManager.getActiveSession() ?: return null
        if (!state.isUnlocked || state.currentSecondary != route || session.slotId != state.activeSlotId ||
            session.sessionId != editorSessionId || session.isWiped) return null
        return editorDrafts.open(session.sessionId, session.slotId, route, state)
    }

    private var editorSessionId: Long? = null

    fun navigateToTab(tab: PrimaryTab) {
        editorDrafts.clear()
        _uiState.update {
            it.copy(
                currentTab = tab,
                searchQuery = if (it.currentTab == tab) it.searchQuery else "",
                currentSecondary = SecondaryDestination.None,
                selectionScope = SelectionScope.NONE,
                selectedIds = emptySet(),
                selectionSessionId = null
            )
        }
    }

    fun navigateToSecondary(destination: SecondaryDestination) {
        if (destination != _uiState.value.currentSecondary) editorDrafts.clear()
        editorSessionId = if (destination.isEditor()) sessionManager.getCurrentSessionId() else null
        _uiState.update {
            it.copy(
                currentSecondary = destination,
                selectionScope = SelectionScope.NONE,
                selectedIds = emptySet(),
                selectionSessionId = null
            )
        }
    }

    fun navigateBack(): Boolean {
        val state = _uiState.value
        if (state.selectionScope != SelectionScope.NONE) {
            clearSelection()
            return true
        }
        val current = state.currentSecondary
        return if (current !is SecondaryDestination.None) {
            editorDrafts.clear()
            _uiState.update { it.copy(currentSecondary = SecondaryDestination.None) }
            true
        } else {
            false
        }
    }

    // ============================================================================================
    // Multi-Select, Bulk Delete & Export (D1-D3)
    // ============================================================================================

    fun enterSelectionMode(scope: SelectionScope, initialId: String? = null) {
        val sid = sessionManager.getCurrentSessionId() ?: return
        if (scope == SelectionScope.NONE) return
        _uiState.update {
            it.copy(
                selectionScope = scope,
                selectedIds = if (initialId != null) setOf(initialId) else emptySet(),
                selectionSessionId = sid
            )
        }
    }

    fun toggleSelection(scope: SelectionScope, id: String) {
        val sid = sessionManager.getCurrentSessionId() ?: return
        _uiState.update { state ->
            if (state.selectionScope != scope || state.selectionSessionId != sid) {
                state.copy(
                    selectionScope = scope,
                    selectedIds = setOf(id),
                    selectionSessionId = sid
                )
            } else {
                val updated = if (state.selectedIds.contains(id)) {
                    state.selectedIds - id
                } else {
                    state.selectedIds + id
                }
                state.copy(selectedIds = updated)
            }
        }
    }

    fun selectAllInScope(scope: SelectionScope, visibleIds: List<String>) {
        val sid = sessionManager.getCurrentSessionId() ?: return
        if (scope == SelectionScope.NONE) return
        _uiState.update { state ->
            val targetSet = visibleIds.toSet()
            val allAlreadySelected = targetSet.isNotEmpty() && state.selectionScope == scope &&
                state.selectionSessionId == sid && state.selectedIds.containsAll(targetSet)
            state.copy(
                selectionScope = scope,
                selectedIds = if (allAlreadySelected) emptySet() else targetSet,
                selectionSessionId = sid
            )
        }
    }

    fun currentSessionId(): Long? = sessionManager.getCurrentSessionId()

    fun narrowSelectionToVisible(scope: SelectionScope, visibleIds: Set<String>) {
        _uiState.update { state ->
            if (state.selectionScope != scope) return@update state
            val narrowed = state.selectedIds.filterTo(LinkedHashSet()) { visibleIds.contains(it) }
            if (narrowed.size == state.selectedIds.size) return@update state
            if (narrowed.isEmpty()) {
                state.copy(
                    selectionScope = SelectionScope.NONE,
                    selectedIds = emptySet(),
                    selectionSessionId = null
                )
            } else {
                state.copy(selectedIds = narrowed)
            }
        }
    }

    fun clearSelection() {
        _uiState.update {
            it.copy(
                selectionScope = SelectionScope.NONE,
                selectedIds = emptySet(),
                selectionSessionId = null
            )
        }
    }

    fun cancelBulkOperation() {
        activeBulkJob?.cancel()
    }

    fun deleteSelectedItems(
        scope: SelectionScope,
        ids: List<String>,
        permanent: Boolean,
        onComplete: (deleted: Int, failed: Int, message: String) -> Unit
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        val state = _uiState.value
        if (expectedSessionId == null || state.selectionSessionId != expectedSessionId || state.selectionScope != scope) {
            clearSelection()
            onComplete(0, ids.size, "Vault session changed. Selection cleared.")
            return
        }
        val validIds = when (scope) {
            SelectionScope.NOTES -> state.notes.map { it.id }.toSet()
            SelectionScope.PASSWORDS -> state.credentials.map { it.id }.toSet()
            SelectionScope.PHOTOS_VIDEOS -> state.media.map { it.id }.toSet()
            SelectionScope.DOCUMENTS -> state.documents.map { it.id }.toSet()
            SelectionScope.SECURE_LINKS -> state.secureLinks.map { it.id }.toSet()
            SelectionScope.NONE -> emptySet()
        }
        val targets = ids.distinct().filter { validIds.contains(it) }
        if (targets.isEmpty()) {
            clearSelection()
            onComplete(0, 0, "No valid items selected.")
            return
        }
        val opId = bulkOpSeq.incrementAndGet()
        activeBulkOpId = opId
        activeBulkJob?.cancel()
        activeBulkJob = viewModelScope.launch(Dispatchers.IO) {
            var deleted = 0
            var failed = 0
            var movedToTrash = false
            try {
                for ((idx, id) in targets.withIndex()) {
                    ensureActive()
                    if (sessionManager.getCurrentSessionId() != expectedSessionId || activeBulkOpId != opId) {
                        throw CancellationException("Vault session changed.")
                    }
                    _uiState.update {
                        if (activeBulkOpId == opId) {
                            it.copy(bulkProgress = BulkProgressState("Deleting selected items...", idx + 1, targets.size))
                        } else it
                    }
                    try {
                        when (scope) {
                            SelectionScope.NOTES -> {
                                val note = _uiState.value.notes.firstOrNull { it.id == id }
                                when {
                                    note == null -> failed++
                                    permanent && note.isTrashed -> {
                                        val removed = repository.deleteTrashedNoteOrCredential(
                                            itemId = id,
                                            expectedClass = NoteRecord::class,
                                            expectedSessionId = expectedSessionId
                                        )
                                        if (removed) deleted++ else failed++
                                    }
                                    !permanent && !note.isTrashed -> {
                                        movedToTrash = true
                                        repository.saveItem(
                                            note.copy(isTrashed = true, updatedAtEpochMs = System.currentTimeMillis()),
                                            expectedSessionId = expectedSessionId
                                        )
                                        deleted++
                                    }
                                    else -> failed++
                                }
                            }
                            SelectionScope.PASSWORDS -> {
                                val cred = _uiState.value.credentials.firstOrNull { it.id == id }
                                when {
                                    cred == null -> failed++
                                    permanent && cred.isTrashed -> {
                                        val removed = repository.deleteTrashedNoteOrCredential(
                                            itemId = id,
                                            expectedClass = CredentialRecord::class,
                                            expectedSessionId = expectedSessionId
                                        )
                                        if (removed) deleted++ else failed++
                                    }
                                    !permanent && !cred.isTrashed -> {
                                        movedToTrash = true
                                        repository.saveItem(
                                            cred.copy(isTrashed = true, updatedAtEpochMs = System.currentTimeMillis()),
                                            expectedSessionId = expectedSessionId
                                        )
                                        deleted++
                                    }
                                    else -> failed++
                                }
                            }
                            SelectionScope.PHOTOS_VIDEOS -> {
                                if (_uiState.value.media.any { it.id == id }) {
                                    repository.deleteItem(id, expectedSessionId = expectedSessionId)
                                    deleted++
                                } else failed++
                            }
                            SelectionScope.DOCUMENTS -> {
                                if (_uiState.value.documents.any { it.id == id }) {
                                    repository.deleteItem(id, expectedSessionId = expectedSessionId)
                                    deleted++
                                } else failed++
                            }
                            SelectionScope.SECURE_LINKS -> {
                                if (_uiState.value.secureLinks.any { it.id == id }) {
                                    repository.deleteItem(id, expectedSessionId = expectedSessionId)
                                    deleted++
                                } else failed++
                            }
                            SelectionScope.NONE -> Unit
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled mid-batch; already-deleted items remain deleted and remaining items stay intact.
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (sessionManager.getCurrentSessionId() == expectedSessionId) {
                        loadActiveVaultItems()
                    }
                    if (activeBulkOpId == opId) {
                        clearSelection()
                        _uiState.update { it.copy(bulkProgress = null) }
                    }
                    val summary = when {
                        deleted == 0 && failed > 0 -> "Could not delete selected items."
                        movedToTrash && failed == 0 -> "Moved $deleted item(s) to Trash."
                        movedToTrash -> "Moved $deleted item(s) to Trash ($failed failed)."
                        failed == 0 -> "Permanently deleted $deleted item(s)."
                        else -> "Permanently deleted $deleted item(s) ($failed failed)."
                    }
                    withContext(Dispatchers.Main) {
                        onComplete(deleted, failed, summary)
                    }
                }
            }
        }
    }

    // ============================================================================================
    // Lifecycle & Security Guards
    // ============================================================================================

    fun onScreenTurnedOff() {
        if (cachedLockOnScreenOff) lockVault()
    }

    fun onAppBackgrounded() {
        isAppInForeground = false
        otaForeground = false
        backgroundAutoLockJob?.cancel()
        backgroundAutoLockJob = null
        sessionManager.onAppBackgrounded()
        val timeoutSec = cachedAutoLockTimeoutSeconds
        val initialRemainingMs = sessionManager.remainingBackgroundLockDelayMs(timeoutSec) ?: return
        if (initialRemainingMs == 0L) {
            sessionManager.lockIfBackgroundTimeoutElapsed(timeoutSec)
            return
        }
        backgroundAutoLockJob = viewModelScope.launch {
            while (isActive && !isAppInForeground) {
                val remainingMs = sessionManager.remainingBackgroundLockDelayMs(cachedAutoLockTimeoutSeconds) ?: break
                if (remainingMs == 0L) {
                    if (!isAppInForeground) {
                        sessionManager.lockIfBackgroundTimeoutElapsed(cachedAutoLockTimeoutSeconds)
                    }
                    break
                }
                delay(remainingMs)
            }
        }
    }

    fun onAppForegrounded() {
        isAppInForeground = true
        otaForeground = true
        backgroundAutoLockJob?.cancel()
        backgroundAutoLockJob = null
        sessionManager.onAppForegrounded(cachedAutoLockTimeoutSeconds)
        clipboardManager.onAppForegrounded()
    }

    fun grantFilePickerImmunity() {
        sessionManager.grantFilePickerImmunity()
    }

    fun clearFilePickerImmunity() = sessionManager.clearFilePickerImmunity()
    fun canEnrollBiometrics(): Boolean {
        val session = sessionManager.getActiveSession() ?: return false
        return session.slotId == VaultSessionManager.REAL_SLOT && !session.isDecoyConfiguredInRealVault
    }

    private fun realSessionId(): Long? =
        sessionManager.getActiveSession()?.takeIf { it.slotId == VaultSessionManager.REAL_SLOT }?.sessionId

    private fun requireRealSession(expectedId: Long? = null): Long {
        val id = realSessionId() ?: throw IllegalStateException("Unlock your main vault to manage cloud backup.")
        check(expectedId == null || id == expectedId) { "Vault session changed. Unlock and try again." }
        return id
    }

    // ============================================================================================
    // Vault Setup & Unlock
    // ============================================================================================

    fun createVault(passwordChars: CharArray, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val res = repository.createInitialVault(passwordChars)
                val nowInitialized = res is AuthResult.Success || repository.isVaultInitialized()
                _uiState.update { it.copy(isLoading = false, isVaultInitialized = nowInitialized) }
                when (res) {
                    is AuthResult.Success -> onResult(true, null)
                    is AuthResult.Error -> onResult(false, res.message)
                    else -> onResult(false, "Initialization failed")
                }
            } finally {
                Arrays.fill(passwordChars, '\u0000')
            }
        }
    }

    fun refreshLockoutState() {
        viewModelScope.launch {
            if (sessionManager.getActiveSession() != null) {
                lockoutTickerJob?.cancel()
                lockoutTickerJob = null
                _uiState.update { it.copy(lockoutRemainingSeconds = 0) }
                return@launch
            }
            val remaining = repository.getLockoutRemainingSeconds()
            if (remaining > 0) {
                startLockoutTicker(remaining)
            } else {
                lockoutTickerJob?.cancel()
                lockoutTickerJob = null
                _uiState.update { it.copy(lockoutRemainingSeconds = 0) }
            }
        }
    }

    private fun startLockoutTicker(initialSeconds: Int) {
        val clamped = initialSeconds.coerceAtLeast(0)
        if (clamped <= 0) {
            lockoutTickerJob?.cancel()
            lockoutTickerJob = null
            _uiState.update { it.copy(lockoutRemainingSeconds = 0) }
            return
        }
        lockoutTickerJob?.cancel()
        _uiState.update { it.copy(lockoutRemainingSeconds = clamped) }
        lockoutTickerJob = viewModelScope.launch {
            var remaining = clamped
            while (remaining > 0) {
                delay(1000L)
                remaining = repository.getLockoutRemainingSeconds()
                _uiState.update { it.copy(lockoutRemainingSeconds = remaining) }
            }
        }
    }

    fun captureUnlockRequestGeneration(): Long = sessionManager.currentAuthRequestGeneration()

    fun unlockWithPassword(passwordChars: CharArray, onResult: (Boolean, String?) -> Unit) {
        val authGeneration = captureUnlockRequestGeneration()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val res = repository.unlockVault(passwordChars, authGeneration)
                _uiState.update { it.copy(isLoading = false) }
                when (res) {
                    is AuthResult.Success -> {
                        lockoutTickerJob?.cancel()
                        lockoutTickerJob = null
                        _uiState.update { it.copy(lockoutRemainingSeconds = 0) }
                        onResult(true, null)
                    }
                    is AuthResult.IncorrectPassword, is AuthResult.InvalidPassword -> {
                        refreshLockoutState()
                        onResult(false, "Incorrect master password.")
                    }
                    is AuthResult.Error -> onResult(false, res.message)
                    is AuthResult.LockedOut -> {
                        startLockoutTicker(res.remainingSeconds)
                        onResult(false, "Too many failed attempts. Try again in ${res.remainingSeconds}s.")
                    }
                }
            } finally {
                Arrays.fill(passwordChars, '\u0000')
            }
        }
    }

    suspend fun getBiometricIvForUnlock(): ByteArray? {
        return repository.getBiometricIvForUnlock()
    }

    private suspend fun reconcileBiometricPreferencesAndKeystore(): String? {
        val dbNonceSha = repository.getBiometricNonceSha256Hex()
        val activeAlias = preferencesRepository.biometricKeyAlias.first()
        val pendingAlias = preferencesRepository.biometricPendingAlias.first()
        val pendingNonceSha = preferencesRepository.biometricPendingNonceSha256.first()
        val resolution = BiometricKeystoreManager.reconcileAliasState(
            activeAlias = activeAlias,
            pendingAlias = pendingAlias,
            pendingNonceSha256 = pendingNonceSha,
            dbBiometricNonceSha256 = dbNonceSha,
            hasKeyInKeystore = { alias -> BiometricKeystoreManager.hasKeystoreKey(alias) }
        )
        if (dbNonceSha == null) {
            preferencesRepository.clearBiometricPreferences()
            BiometricKeystoreManager.deleteBiometricKey()
            return null
        }
        if (resolution.shouldPromotePendingAlias && !resolution.unlockAlias.isNullOrBlank()) {
            preferencesRepository.commitPendingBiometricAlias(resolution.unlockAlias)
        } else if (resolution.shouldClearPending) {
            preferencesRepository.clearPendingBiometricCommit()
        }
        resolution.staleAliasToRetire?.let { BiometricKeystoreManager.retireAlias(it) }
        return resolution.unlockAlias
    }

    suspend fun getBiometricUnlockInfo(): Pair<ByteArray, String?>? {
        val resolvedAlias = reconcileBiometricPreferencesAndKeystore()
        val iv = repository.getBiometricIvForUnlock() ?: return null
        return iv to resolvedAlias
    }

    suspend fun getActiveBiometricAlias(): String? {
        return reconcileBiometricPreferencesAndKeystore()
            ?: preferencesRepository.biometricKeyAlias.first()
    }

    suspend fun enrollBiometrics(cipher: Cipher, targetAlias: String? = null): Boolean {
        var dbCommitted = false
        return try {
            val ok = repository.enrollBiometricKey(cipher) { nonceSha256 ->
                if (!targetAlias.isNullOrBlank()) {
                    preferencesRepository.stagePendingBiometricCommit(targetAlias, nonceSha256)
                }
            }
            if (ok) {
                dbCommitted = true
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (!targetAlias.isNullOrBlank()) {
                        preferencesRepository.commitPendingBiometricAlias(targetAlias)
                        BiometricKeystoreManager.commitStagedAliasAndRetirePrevious(targetAlias)
                    } else {
                        preferencesRepository.setBiometricUnlockEnabled(true)
                    }
                }
                _uiState.update {
                    it.copy(
                        isBiometricsConfigured = true,
                        privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = true)
                    )
                }
            } else if (!targetAlias.isNullOrBlank()) {
                preferencesRepository.clearPendingBiometricCommit()
                BiometricKeystoreManager.discardStagedAlias(targetAlias)
            }
            ok
        } catch (t: Throwable) {
            if (!dbCommitted && !targetAlias.isNullOrBlank()) {
                runCatching { preferencesRepository.clearPendingBiometricCommit() }
                BiometricKeystoreManager.discardStagedAlias(targetAlias)
            }
            if (t is CancellationException) throw t
            false
        }
    }

    fun unlockWithBiometric(cipher: Cipher, authGeneration: Long, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val res = repository.unlockWithBiometric(cipher, authGeneration)
            _uiState.update { it.copy(isLoading = false) }
            when (res) {
                is com.tpeditz.privatevault.v2.data.AuthResult.Success -> {
                    lockoutTickerJob?.cancel()
                    lockoutTickerJob = null
                    _uiState.update { it.copy(lockoutRemainingSeconds = 0) }
                    loadActiveVaultItems()
                    onResult(true, null)
                }
                is com.tpeditz.privatevault.v2.data.AuthResult.LockedOut -> {
                    startLockoutTicker(res.remainingSeconds)
                    onResult(false, "Too many failed attempts. Try again in ${res.remainingSeconds}s.")
                }
                is com.tpeditz.privatevault.v2.data.AuthResult.Error -> onResult(false, res.message)
                else -> onResult(false, "Biometric authentication failed. Please use your password.")
            }
        }
    }

    fun lockVault() {
        backgroundAutoLockJob?.cancel()
        backgroundAutoLockJob = null
        sessionManager.lockNow()
    }

    // ============================================================================================
    // Item Loading & Reactive Metrics
    // ============================================================================================

    fun loadActiveVaultItems() {
        val expectedSessionId = sessionManager.getCurrentSessionId() ?: return
        loadItemsJob?.cancel()
        loadItemsJob = viewModelScope.launch {
            val auditResult = try {
                repository.getAllItemsForActiveSlotWithAudit(expectedSessionId)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
            if (sessionManager.getCurrentSessionId() != expectedSessionId) return@launch
            val items = auditResult.items

            val notes = items.filterIsInstance<NoteRecord>()
            val credentials = items.filterIsInstance<CredentialRecord>()
            val media = items.filterIsInstance<MediaRecord>()
            val documents = items.filterIsInstance<DocumentRecord>()
            val links = items.filterIsInstance<SecureLinkRecord>()
            val folders = items.filterIsInstance<VaultFolder>()
            val albums = items.filterIsInstance<VaultAlbumRecord>()
            val authenticators = items.filterIsInstance<AuthenticatorRecord>()

            // Compute password strength audit metrics
            val passwordsList = credentials.filter { !it.isTrashed && !it.isArchived }.map { it.password }
            val reuseMap = OfflinePasswordStrengthEstimator.computeVaultReuseFrequencyMap(passwordsList)
            val reusedSet = reuseMap.filter { it.value > 1 }.keys

            var weakCount = 0
            var reusedCount = 0
            var scoreSum = 0

            passwordsList.forEach { pwd ->
                val report = OfflinePasswordStrengthEstimator.evaluate(pwd, existingVaultPasswords = reusedSet)
                scoreSum += report.score
                if (report.band == OfflinePasswordStrengthEstimator.StrengthBand.CRITICAL ||
                    report.band == OfflinePasswordStrengthEstimator.StrengthBand.WEAK
                ) {
                    weakCount++
                }
                if (reusedSet.contains(pwd)) {
                    reusedCount++
                }
            }

            val avgScore = if (passwordsList.isNotEmpty()) scoreSum / passwordsList.size else 0
            val (fullDate, partialDate) = preferencesRepository.localBackupDates.first()
            val lastLocal = preferencesRepository.lastLocalBackupEpochMs.first()
            val real = realSessionId() == expectedSessionId
            val lastCloud = if (real) preferencesRepository.lastCloudBackupEpochMs.first() else 0L
            val autoBackup = real && preferencesRepository.autoCloudBackupEnabled.first()
            val bio = real && preferencesRepository.biometricUnlockEnabled.first() &&
                BiometricKeystoreManager.hasKeystoreKey()
            val screenSec = preferencesRepository.screenshotProtectionEnabled.first()
            val timeoutSec = preferencesRepository.autoLockTimeoutSeconds.first()

            val currentOta = otaUpdateManager.otaState.value
            val updateAvailable = currentOta is OtaState.UpdateAvailable ||
                currentOta is OtaState.ReadyToInstall ||
                currentOta is OtaState.NeedsUnknownSourcesPermission

            val hasCloudRecoveryKey = real && AutoCloudBackupKeyStore.hasRecoveryPassword(context)
            val metrics = PrivacyHealthMetrics(
                totalItemsCount = notes.count { !it.isTrashed } + credentials.count { !it.isTrashed } +
                    media.count { !it.isTrashed } + documents.count { !it.isTrashed } +
                    links.count { !it.isTrashed } + authenticators.count { !it.isTrashed },
                averagePasswordScore = avgScore,
                weakPasswordsCount = weakCount,
                reusedPasswordsCount = reusedCount,
                lastFullLocalMs = fullDate, lastPartialLocalMs = partialDate,
                lastLocalBackupEpochMs = lastLocal,
                lastCloudBackupEpochMs = lastCloud,
                isAutoBackupEnabled = autoBackup,
                isBiometricEnabled = bio,
                isScreenshotProtected = screenSec,
                autoLockTimeoutSeconds = timeoutSec,
                isUpdateAvailable = updateAvailable
            )

            ensureActive()
            sessionManager.runIfCurrentSession(expectedSessionId) {
              _uiState.update {
                it.copy(
                    isBiometricsConfigured = bio,
                    autoCloudBackupKeyConfigured = hasCloudRecoveryKey,
                    notes = notes,
                    credentials = credentials,
                    media = media,
                    documents = documents,
                    secureLinks = links,
                    folders = folders,
                    albums = albums,
                    authenticators = authenticators,
                    privacyMetrics = metrics
                )
              }
            }
            preparePendingAutoCloudBackupIfNeeded()
        }
    }

    // ============================================================================================
    // Notes CRUD
    // ============================================================================================

    fun saveNote(
        note: NoteRecord,
        onComplete: ((Boolean, String?) -> Unit)? = null
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        if (expectedSessionId == null || !_uiState.value.isUnlocked) {
            onComplete?.invoke(false, "Your vault was locked. Unlock it and try again.")
            return
        }
        if (!activeNoteSaveIds.add(note.id)) {
            onComplete?.invoke(false, "Save already in progress.")
            return
        }
        viewModelScope.launch {
            try {
                val persisted = checklistSaveCoordinator.saveExplicitNote(note, expectedSessionId)
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    onComplete?.invoke(false, "Your vault was locked before saving finished.")
                    return@launch
                }
                _uiState.update { state ->
                    state.copy(notes = state.notes.map { if (it.id == persisted.id) persisted else it })
                }
                loadActiveVaultItems()
                onComplete?.invoke(true, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onComplete?.invoke(false, VaultErrorMapper.mapVaultActionError(e))
            } finally {
                activeNoteSaveIds.remove(note.id)
            }
        }
    }

    fun toggleChecklistItem(noteId: String, entryId: String) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        if (expectedSessionId == null || !_uiState.value.isUnlocked) return

        var updatedNote: NoteRecord? = null
        _uiState.update { state ->
            val current = state.notes.find { it.id == noteId } ?: return@update state
            val updatedEntries = current.checklistItems.map {
                if (it.id == entryId) it.copy(isChecked = !it.isChecked) else it
            }
            val next = current.copy(
                checklistItems = updatedEntries,
                updatedAtEpochMs = System.currentTimeMillis()
            )
            updatedNote = next
            state.copy(notes = state.notes.map { if (it.id == noteId) next else it })
        }
        val queuedNote = updatedNote ?: return
        checklistSaveCoordinator.stageChecklistToggle(queuedNote)

        viewModelScope.launch {
            try {
                checklistSaveCoordinator.flushStagedChecklistToggle(noteId, expectedSessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(activeSnackbarMessage = VaultErrorMapper.mapVaultActionError(e)) }
                loadActiveVaultItems()
            } finally {
                if (!checklistSaveCoordinator.hasPendingToggles(noteId) &&
                    sessionManager.getCurrentSessionId() == expectedSessionId
                ) {
                    loadActiveVaultItems()
                }
            }
        }
    }

    fun clearActiveFeedbackMessages() {
        _uiState.update { it.copy(activeSnackbarMessage = null, activeErrorMessage = null) }
    }

    private fun launchSessionPinnedMutation(block: suspend (expectedSessionId: Long) -> Unit) {
        val expectedSessionId = sessionManager.getCurrentSessionId() ?: run {
            _uiState.update { it.copy(activeErrorMessage = "Vault is locked. Unlock your vault to continue.") }
            return
        }
        viewModelScope.launch {
            try {
                if (sessionManager.getCurrentSessionId() != expectedSessionId) return@launch
                block(expectedSessionId)
                if (sessionManager.getCurrentSessionId() == expectedSessionId) {
                    loadActiveVaultItems()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(activeErrorMessage = VaultErrorMapper.mapVaultActionError(e)) }
            }
        }
    }

    fun deleteNote(noteId: String, permanent: Boolean = false) {
        launchSessionPinnedMutation { expectedSessionId ->
            if (permanent) {
                repository.deleteTrashedNoteOrCredential(
                    itemId = noteId,
                    expectedClass = NoteRecord::class,
                    expectedSessionId = expectedSessionId
                )
            } else {
                val note = _uiState.value.notes.find { it.id == noteId } ?: return@launchSessionPinnedMutation
                repository.saveItem(
                    note.copy(isTrashed = true, updatedAtEpochMs = System.currentTimeMillis()),
                    expectedSessionId = expectedSessionId
                )
            }
        }
    }

    fun restoreNoteFromTrash(noteId: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            val note = _uiState.value.notes.find { it.id == noteId } ?: return@launchSessionPinnedMutation
            repository.saveItem(
                note.copy(isTrashed = false, updatedAtEpochMs = System.currentTimeMillis()),
                expectedSessionId = expectedSessionId
            )
        }
    }

    // ============================================================================================
    // Credentials CRUD & History
    // ============================================================================================

    fun saveEditorItem(item: com.tpeditz.privatevault.v2.data.VaultItem, done: (String?) -> Unit) {
        val sid = sessionManager.getCurrentSessionId() ?: return done("Unlock the vault to save.")
        val now = System.currentTimeMillis()
        val record = when (item) {
            is CredentialRecord -> item.copy(updatedAtEpochMs = now)
            is SecureLinkRecord -> item.copy(updatedAtEpochMs = now)
            else -> return done("Unsupported item")
        }
        viewModelScope.launch {
            try {
                repository.saveItem(record, expectedSessionId = sid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sessionManager.getCurrentSessionId() == sid) done(VaultErrorMapper.mapVaultActionError(e))
                return@launch
            }
            if (sessionManager.getCurrentSessionId() == sid) {
                loadActiveVaultItems()
                done(null)
            }
        }
    }

    fun saveCredential(cred: CredentialRecord) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.saveItem(
                cred.copy(updatedAtEpochMs = System.currentTimeMillis()),
                expectedSessionId = expectedSessionId
            )
        }
    }

    fun deleteCredential(id: String, permanent: Boolean = false) {
        launchSessionPinnedMutation { expectedSessionId ->
            if (permanent) {
                repository.deleteTrashedNoteOrCredential(
                    itemId = id,
                    expectedClass = CredentialRecord::class,
                    expectedSessionId = expectedSessionId
                )
            } else {
                val cred = _uiState.value.credentials.find { it.id == id } ?: return@launchSessionPinnedMutation
                repository.saveItem(
                    cred.copy(isTrashed = true, updatedAtEpochMs = System.currentTimeMillis()),
                    expectedSessionId = expectedSessionId
                )
            }
        }
    }

    fun restoreSelected(scope: SelectionScope, ids: Set<String>) {
        val snapshot = _uiState.value
        val sid = sessionManager.getCurrentSessionId() ?: return
        val type = when (scope) {
            SelectionScope.NOTES -> NoteRecord::class
            SelectionScope.PASSWORDS -> CredentialRecord::class
            else -> return
        }
        if (snapshot.selectionScope != SelectionScope.NONE &&
            (snapshot.selectionScope != scope || snapshot.selectionSessionId != sid)) return
        if (ids.isEmpty() || snapshot.bulkProgress != null) return
        clearSelection()
        viewModelScope.launch {
            var restored = 0
            try {
                for (id in ids) {
                    if (sessionManager.getCurrentSessionId() != sid) return@launch
                    if (repository.restoreTrashedRecord(id, type, sid)) restored++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sessionManager.getCurrentSessionId() == sid)
                    _uiState.update { it.copy(activeErrorMessage = VaultErrorMapper.mapVaultActionError(e)) }
            } finally {
                if (sessionManager.getCurrentSessionId() == sid) {
                    loadActiveVaultItems()
                    _uiState.update { it.copy(activeSnackbarMessage = "Restored $restored of ${ids.size}") }
                }
            }
        }
    }

    fun restoreCredentialFromTrash(id: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            val cred = _uiState.value.credentials.find { it.id == id } ?: return@launchSessionPinnedMutation
            repository.saveItem(
                cred.copy(isTrashed = false, updatedAtEpochMs = System.currentTimeMillis()),
                expectedSessionId = expectedSessionId
            )
        }
    }

    fun restorePreviousPassword(credentialId: String, historyEntry: PasswordHistoryEntry) {
        val cred = _uiState.value.credentials.find { it.id == credentialId } ?: return
        saveCredential(cred.copy(password = historyEntry.password))
    }

    fun copySensitivePassword(label: String, password: String) {
        viewModelScope.launch {
            val ttl = preferencesRepository.clipboardTtlSeconds.first()
            clipboardManager.copySensitiveSecret(label, password, ttl)
        }
    }

    fun copyPublicText(label: String, text: String) {
        clipboardManager.copyPublicText(label, text)
    }

    fun importCsv(inputStream: InputStream, onComplete: (Int, Int, String?) -> Unit) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                inputStream.use { stream ->
                    if (expectedSessionId == null) {
                        withContext(Dispatchers.Main) {
                            onComplete(0, 0, "Unlock your vault before importing credentials.")
                        }
                        return@launch
                    }
                    val res = repository.importCredentialsFromCsv(stream, expectedSessionId = expectedSessionId)
                    loadActiveVaultItems()
                    withContext(Dispatchers.Main) { onComplete(res.first, res.second, null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val friendly = when {
                    e.message.orEmpty().contains("session", ignoreCase = true) ||
                        e.message.orEmpty().contains("locked", ignoreCase = true) ->
                        "Import stopped because the vault session changed or locked."
                    e is IllegalArgumentException && !e.message.isNullOrBlank() -> e.message!!
                    else -> "Could not import CSV file. Check the file format and try again."
                }
                withContext(Dispatchers.Main) { onComplete(0, 0, friendly) }
            }
        }
    }

    // ============================================================================================
    // Media, Documents, Secure Links, Albums
    // ============================================================================================

    fun saveLink(link: SecureLinkRecord) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.saveItem(
                link.copy(updatedAtEpochMs = System.currentTimeMillis()),
                expectedSessionId = expectedSessionId
            )
        }
    }

    fun deleteLink(id: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.deleteItem(id, expectedSessionId = expectedSessionId)
        }
    }

    fun createAlbum(name: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            val album = VaultAlbumRecord(name = name)
            repository.saveItem(album, expectedSessionId = expectedSessionId)
        }
    }

    fun assignMediaToAlbum(mediaId: String, albumId: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            val media = _uiState.value.media.find { it.id == mediaId } ?: return@launchSessionPinnedMutation
            repository.saveItem(media.copy(albumId = albumId), expectedSessionId = expectedSessionId)
        }
    }

    fun moveToAlbum(ids: Set<String>, albumId: String) {
        val state = _uiState.value
        if (state.selectionScope != SelectionScope.PHOTOS_VIDEOS ||
            state.selectionSessionId != sessionManager.getCurrentSessionId() ||
            (albumId.isNotEmpty() && state.albums.none { it.id == albumId })) return
        val targets = state.media.filter { it.id in ids && it.id in state.selectedIds }
        clearSelection()
        launchSessionPinnedMutation { expectedSessionId ->
            for (media in targets) {
                repository.saveItem(media.copy(albumId = albumId, updatedAtEpochMs = System.currentTimeMillis()), expectedSessionId)
            }
        }
    }

    fun deleteAlbum(albumId: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            for (media in _uiState.value.media.filter { it.albumId == albumId }) {
                repository.saveItem(media.copy(albumId = "", updatedAtEpochMs = System.currentTimeMillis()), expectedSessionId)
            }
            repository.deleteItem(albumId, expectedSessionId = expectedSessionId)
        }
    }

    fun deleteMedia(id: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.deleteItem(id, expectedSessionId = expectedSessionId)
        }
    }

    fun setPendingSharedText(rawText: String?) {
        val sanitized = rawText?.trim()?.take(100_000).orEmpty()
        if (sanitized.isNotBlank()) {
            val looksLikeUrl = sanitized.startsWith("https://", ignoreCase = true) ||
                sanitized.startsWith("http://", ignoreCase = true)
            val initialTitle = if (looksLikeUrl) {
                runCatching { Uri.parse(sanitized).host }.getOrNull().orEmpty().ifBlank { "Shared Link" }
            } else {
                sanitized.lineSequence().firstOrNull { it.isNotBlank() }?.take(50) ?: "Shared Note"
            }
            val draft = PendingShareDraft(
                id = shareDraftSeq.incrementAndGet(),
                saveAsLink = looksLikeUrl,
                title = initialTitle,
                content = sanitized
            )
            _uiState.update { it.copy(pendingShareDraft = draft) }
        }
    }

    fun updatePendingShareDraft(
        draftId: Long,
        saveAsLink: Boolean? = null,
        title: String? = null,
        content: String? = null
    ) {
        _uiState.update { state ->
            val current = state.pendingShareDraft?.takeIf { it.id == draftId } ?: return@update state
            if (current.isSaving) return@update state
            state.copy(
                pendingShareDraft = current.copy(
                    saveAsLink = saveAsLink ?: current.saveAsLink,
                    title = title ?: current.title,
                    content = content ?: current.content,
                    errorMessage = null
                )
            )
        }
    }

    fun savePendingShareDraft(draftId: Long) {
        val previous = _uiState.getAndUpdate { state ->
            val current = state.pendingShareDraft?.takeIf { it.id == draftId && !it.isSaving }
                ?: return@getAndUpdate state
            state.copy(pendingShareDraft = current.copy(isSaving = true, errorMessage = null))
        }
        val draft = previous.pendingShareDraft?.takeIf { it.id == draftId && !it.isSaving } ?: return
        val onComplete: (Boolean, String?) -> Unit = { ok, err ->
            _uiState.update { it.finishPendingShareSave(draftId, ok, err) }
        }
        if (draft.saveAsLink) {
            saveSharedTextAsLink(draft.title, draft.content, onComplete)
        } else {
            saveSharedTextAsNote(draft.title, draft.content, onComplete)
        }
    }

    fun dismissPendingShareDraft(draftId: Long) {
        _uiState.update { state ->
            val draft = state.pendingShareDraft
            if (draft?.id == draftId && !draft.isSaving) state.copy(pendingShareDraft = null) else state
        }
    }

    private fun launchSessionPinnedSharedSave(
        successSnackbar: String,
        onComplete: (Boolean, String?) -> Unit,
        buildRecord: () -> VaultItem?
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId() ?: run {
            onComplete(false, "Your vault is locked. Unlock it and try again.")
            return
        }
        viewModelScope.launch {
            try {
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    onComplete(false, "Your vault was locked. Unlock it and try again.")
                    return@launch
                }
                val record = buildRecord() ?: return@launch
                repository.saveItem(record, expectedSessionId = expectedSessionId)
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    onComplete(false, "Your vault was locked. Unlock it and try again.")
                    return@launch
                }
                loadActiveVaultItems()
                _uiState.update { it.copy(activeSnackbarMessage = successSnackbar) }
                onComplete(true, null)
            } catch (e: CancellationException) {
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    onComplete(false, "Your vault was locked. Unlock it and try again.")
                } else {
                    onComplete(false, "Save was cancelled.")
                }
                throw e
            } catch (e: Exception) {
                onComplete(false, VaultErrorMapper.mapVaultActionError(e))
            }
        }
    }

    private fun saveSharedTextAsNote(
        title: String,
        body: String,
        onComplete: (Boolean, String?) -> Unit
    ) {
        launchSessionPinnedSharedSave(
            successSnackbar = "Saved shared text as note",
            onComplete = onComplete
        ) {
            val cleanBody = body.trim().take(100_000)
            if (cleanBody.isBlank()) {
                onComplete(false, "Cannot save an empty shared item.")
                return@launchSessionPinnedSharedSave null
            }
            val resolvedTitle = title.trim().ifBlank {
                cleanBody.lineSequence().firstOrNull { it.isNotBlank() }?.take(60) ?: "Shared Note"
            }
            val now = System.currentTimeMillis()
            NoteRecord(
                title = resolvedTitle,
                body = cleanBody,
                category = "Shared",
                createdAtEpochMs = now,
                updatedAtEpochMs = now
            )
        }
    }

    private fun saveSharedTextAsLink(
        title: String,
        url: String,
        onComplete: (Boolean, String?) -> Unit
    ) {
        launchSessionPinnedSharedSave(
            successSnackbar = "Saved shared link to vault",
            onComplete = onComplete
        ) {
            val cleanUrl = url.trim().take(4_096)
            if (cleanUrl.isBlank()) {
                onComplete(false, "Please enter a valid link or URL.")
                return@launchSessionPinnedSharedSave null
            }
            val resolvedTitle = title.trim().ifBlank {
                runCatching { android.net.Uri.parse(cleanUrl).host }.getOrNull()?.takeIf { !it.isNullOrBlank() }
                    ?: "Shared Link"
            }
            val now = System.currentTimeMillis()
            SecureLinkRecord(
                title = resolvedTitle,
                url = cleanUrl,
                createdAtEpochMs = now,
                updatedAtEpochMs = now
            )
        }
    }

    fun deleteDocument(id: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.deleteItem(id, expectedSessionId = expectedSessionId)
        }
    }

    // ============================================================================================
    // Media & Documents Import & Crypto Viewers
    // ============================================================================================

    fun importVisualMedia(
        uris: List<Uri>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onComplete: (Int, Int) -> Unit = { _, _ -> }
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        if (expectedSessionId == null) {
            onComplete(0, uris.size)
            return
        }
        viewModelScope.launch {
            var imported = 0
            var failed = 0
            val total = uris.size
            for ((index, uri) in uris.withIndex()) {
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    failed += (total - index)
                    break
                }
                onProgress(index, total)
                try {
                    repository.importVisualMediaFromUri(uri, expectedSessionId = expectedSessionId)
                    imported++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeVaultLogger.e("Media", "Import failed for item $index", e)
                    failed++
                }
            }
            if (sessionManager.getCurrentSessionId() == expectedSessionId) {
                loadActiveVaultItems()
            }
            withContext(Dispatchers.Main) { onComplete(imported, failed) }
        }
    }

    fun importDocuments(
        uris: List<Uri>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onComplete: (Int, Int) -> Unit = { _, _ -> }
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        if (expectedSessionId == null) {
            onComplete(0, uris.size)
            return
        }
        viewModelScope.launch {
            var imported = 0
            var failed = 0
            val total = uris.size
            for ((index, uri) in uris.withIndex()) {
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    failed += (total - index)
                    break
                }
                onProgress(index, total)
                try {
                    repository.importDocumentFromUri(uri, expectedSessionId = expectedSessionId)
                    imported++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeVaultLogger.e("Document", "Import failed for item $index", e)
                    failed++
                }
            }
            if (sessionManager.getCurrentSessionId() == expectedSessionId) {
                loadActiveVaultItems()
            }
            withContext(Dispatchers.Main) { onComplete(imported, failed) }
        }
    }

    suspend fun exportDecryptedMediaToStream(
        mediaRecord: MediaRecord,
        outputStream: OutputStream,
        expectedSessionId: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): Long {
        val expectedId = expectedSessionId ?: sessionManager.getCurrentSessionId() ?: error("Unlock your vault first.")
        return repository.exportDecryptedMediaToStream(
            mediaRecord = mediaRecord,
            outputStream = outputStream,
            expectedSessionId = expectedId,
            isCancelled = isCancelled
        )
    }

    fun saveMediaListToGallery(
        mediaList: List<MediaRecord>,
        onComplete: (saved: Int, failed: Int, cancelled: Boolean) -> Unit
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        if (expectedSessionId == null || mediaList.isEmpty()) {
            onComplete(0, mediaList.size, false)
            return
        }
        val opId = bulkOpSeq.incrementAndGet()
        activeBulkOpId = opId
        activeBulkJob?.cancel()
        activeBulkJob = viewModelScope.launch(Dispatchers.IO) {
            var saved = 0
            var failed = 0
            var cancelled = false
            try {
                for ((idx, media) in mediaList.withIndex()) {
                    ensureActive()
                    if (sessionManager.getCurrentSessionId() != expectedSessionId || activeBulkOpId != opId) {
                        throw CancellationException("Vault session changed.")
                    }
                    _uiState.update {
                        if (activeBulkOpId == opId) {
                            it.copy(bulkProgress = BulkProgressState("Saving to Gallery...", idx + 1, mediaList.size))
                        } else it
                    }
                    try {
                        val ok = VaultExportHelper.exportMediaToGallery(
                            context = context,
                            displayName = VaultExportHelper.resolveExportDisplayName(
                                originalFileName = media.originalFileName,
                                title = media.title,
                                mimeType = media.mimeType,
                                fallbackBase = if (media.mediaKind == com.tpeditz.privatevault.v2.data.MediaKind.VIDEO) "vault_video" else "vault_photo"
                            ),
                            mimeType = media.mimeType,
                            mediaKind = media.mediaKind,
                            expectedBytes = media.originalSizeBytes
                        ) { os ->
                            repository.exportDecryptedMediaToStream(
                                mediaRecord = media,
                                outputStream = os,
                                expectedSessionId = expectedSessionId,
                                isCancelled = { !isActive || sessionManager.getCurrentSessionId() != expectedSessionId }
                            )
                        }
                        if (ok) saved++ else failed++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
            } catch (_: CancellationException) {
                cancelled = true
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (activeBulkOpId == opId) {
                        _uiState.update { it.copy(bulkProgress = null) }
                        clearSelection()
                    }
                    withContext(Dispatchers.Main) {
                        onComplete(saved, failed, cancelled)
                    }
                }
            }
        }
    }

    fun exportItemsToTree(
        treeUri: Uri,
        mediaList: List<MediaRecord> = emptyList(),
        documentList: List<DocumentRecord> = emptyList(),
        onComplete: (saved: Int, failed: Int, cancelled: Boolean) -> Unit
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        val total = mediaList.size + documentList.size
        if (expectedSessionId == null || total == 0) {
            onComplete(0, total, false)
            return
        }
        val opId = bulkOpSeq.incrementAndGet()
        activeBulkOpId = opId
        activeBulkJob?.cancel()
        activeBulkJob = viewModelScope.launch(Dispatchers.IO) {
            var saved = 0
            var failed = 0
            var cancelled = false
            try {
                val existingNames = VaultExportHelper.queryTreeChildNames(context, treeUri)
                var index = 0
                for (media in mediaList) {
                    ensureActive()
                    if (sessionManager.getCurrentSessionId() != expectedSessionId || activeBulkOpId != opId) {
                        throw CancellationException("Vault session changed.")
                    }
                    index++
                    _uiState.update {
                        if (activeBulkOpId == opId) {
                            it.copy(bulkProgress = BulkProgressState("Exporting to Files...", index, total))
                        } else it
                    }
                    try {
                        val ok = VaultExportHelper.exportToSafTree(
                            context = context,
                            treeUri = treeUri,
                            requestedName = VaultExportHelper.resolveExportDisplayName(
                                originalFileName = media.originalFileName,
                                title = media.title,
                                mimeType = media.mimeType,
                                fallbackBase = if (media.mediaKind == com.tpeditz.privatevault.v2.data.MediaKind.VIDEO) "vault_video" else "vault_photo"
                            ),
                            mimeType = media.mimeType,
                            expectedBytes = media.originalSizeBytes,
                            existingNames = existingNames
                        ) { os ->
                            repository.exportDecryptedMediaToStream(
                                mediaRecord = media,
                                outputStream = os,
                                expectedSessionId = expectedSessionId,
                                isCancelled = { !isActive || sessionManager.getCurrentSessionId() != expectedSessionId }
                            )
                        }
                        if (ok) saved++ else failed++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
                for (doc in documentList) {
                    ensureActive()
                    if (sessionManager.getCurrentSessionId() != expectedSessionId || activeBulkOpId != opId) {
                        throw CancellationException("Vault session changed.")
                    }
                    index++
                    _uiState.update {
                        if (activeBulkOpId == opId) {
                            it.copy(bulkProgress = BulkProgressState("Exporting to Files...", index, total))
                        } else it
                    }
                    try {
                        val ok = VaultExportHelper.exportToSafTree(
                            context = context,
                            treeUri = treeUri,
                            requestedName = VaultExportHelper.resolveExportDisplayName(
                                originalFileName = doc.originalFileName,
                                title = doc.title,
                                mimeType = doc.mimeType,
                                fallbackBase = "vault_document"
                            ),
                            mimeType = doc.mimeType,
                            expectedBytes = doc.originalSizeBytes,
                            existingNames = existingNames
                        ) { os ->
                            repository.exportDecryptedDocumentToStream(
                                documentRecord = doc,
                                outputStream = os,
                                expectedSessionId = expectedSessionId,
                                isCancelled = { !isActive || sessionManager.getCurrentSessionId() != expectedSessionId }
                            )
                        }
                        if (ok) saved++ else failed++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
            } catch (_: CancellationException) {
                cancelled = true
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (activeBulkOpId == opId) {
                        _uiState.update { it.copy(bulkProgress = null) }
                        clearSelection()
                    }
                    withContext(Dispatchers.Main) {
                        onComplete(saved, failed, cancelled)
                    }
                }
            }
        }
    }

    suspend fun loadDecryptedPhotoBytes(mediaRecord: MediaRecord): ByteArray {
        return repository.loadDecryptedPhotoBytes(mediaRecord)
    }

    suspend fun loadDecryptedThumbnailBytes(mediaRecord: MediaRecord): ByteArray? {
        val initialSession = sessionManager.getActiveSession() ?: return null
        if (initialSession.isWiped) return null
        val activeSessionId = initialSession.sessionId
        val cacheKey = "${activeSessionId}_${mediaRecord.id}"
        synchronized(thumbnailCacheLock) {
            val stillValid = sessionManager.getActiveSession()
            if (stillValid == null || stillValid.sessionId != activeSessionId || stillValid.isWiped) {
                return null
            }
            decryptedThumbnailCache.get(cacheKey)?.let { return it.copyOf() }
        }
        val bytes = runCatching { repository.loadDecryptedThumbnailBytes(mediaRecord) }.getOrNull() ?: return null
        val postLoadSession = sessionManager.getActiveSession()
        if (postLoadSession == null || postLoadSession.sessionId != activeSessionId || postLoadSession.isWiped) {
            Arrays.fill(bytes, 0.toByte())
            return null
        }
        if (bytes.size <= 2 * 1024 * 1024) {
            synchronized(thumbnailCacheLock) {
                val insideLockSession = sessionManager.getActiveSession()
                if (insideLockSession != null && insideLockSession.sessionId == activeSessionId && !insideLockSession.isWiped) {
                    decryptedThumbnailCache.put(cacheKey, bytes)
                    return bytes.copyOf()
                }
            }
            Arrays.fill(bytes, 0.toByte())
            return null
        }
        return bytes
    }

    suspend fun openEncryptedVideoDataSource(mediaRecord: MediaRecord): StreamingMediaCryptoEngine.EncryptedChunkMediaDataSource {
        return repository.openEncryptedVideoDataSource(mediaRecord)
    }

    suspend fun loadDecryptedDocumentBytes(documentRecord: DocumentRecord): ByteArray {
        return repository.loadDecryptedDocumentBytes(documentRecord)
    }

    suspend fun loadDecryptedDocumentPreviewBytes(
        documentRecord: DocumentRecord,
        maxPreviewBytes: Int = 2 * 1024 * 1024
    ): ByteArray {
        return repository.loadDecryptedDocumentPreviewBytes(documentRecord, maxPreviewBytes)
    }

    suspend fun exportDecryptedDocumentToStream(
        documentRecord: DocumentRecord,
        outputStream: OutputStream,
        expectedSessionId: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): Long {
        val resolvedSessionId = expectedSessionId ?: sessionManager.getCurrentSessionId()
        return repository.exportDecryptedDocumentToStream(
            documentRecord = documentRecord,
            outputStream = outputStream,
            expectedSessionId = resolvedSessionId,
            isCancelled = isCancelled
        )
    }

    // ============================================================================================
    // Settings, Security & Decoy Provisioning
    // ============================================================================================

    fun setScreenshotProtection(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.setScreenshotProtectionEnabled(enabled)
            }.onSuccess {
                _uiState.update {
                    it.copy(
                        screenshotProtectionEnabled = enabled,
                        privacyMetrics = it.privacyMetrics.copy(isScreenshotProtected = enabled)
                    )
                }
            }.onFailure {
                _uiState.update { it.copy(activeSnackbarMessage = "Could not save screenshot protection preference.") }
            }
        }
    }

    fun setLockOnScreenOff(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.setLockOnScreenOff(enabled)
            }.onSuccess {
                cachedLockOnScreenOff = enabled
                _uiState.update { it.copy(lockOnScreenOff = enabled) }
            }.onFailure {
                _uiState.update { it.copy(activeSnackbarMessage = "Could not save screen-off lock preference.") }
            }
        }
    }

    fun setAutoLockTimeout(seconds: Int) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.setAutoLockTimeoutSeconds(seconds)
            }.onSuccess {
                cachedAutoLockTimeoutSeconds = seconds
                _uiState.update {
                    it.copy(
                        autoLockTimeoutSeconds = seconds,
                        privacyMetrics = it.privacyMetrics.copy(autoLockTimeoutSeconds = seconds)
                    )
                }
            }.onFailure {
                _uiState.update { it.copy(activeSnackbarMessage = "Could not save auto-lock timeout.") }
            }
        }
    }

    fun setClipboardTtl(seconds: Int) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.setClipboardTtlSeconds(seconds)
            }.onSuccess {
                _uiState.update { it.copy(clipboardTtlSeconds = seconds) }
            }.onFailure {
                _uiState.update { it.copy(activeSnackbarMessage = "Could not save clipboard timer preference.") }
            }
        }
    }

    private fun computeIsCloudRecoveryLegacyShort(): Boolean {
        val session = sessionManager.getActiveSession()
        val chars = AutoCloudBackupKeyStore.readRecoveryPasswordForRealSession(context, session) ?: return false
        return try {
            PasswordPolicy.isShortLegacyPassword(chars)
        } finally {
            Arrays.fill(chars, '\u0000')
        }
    }

    fun refreshSystemSecurityStatus() {
        viewModelScope.launch {
            val reconciledAlias = reconcileBiometricPreferencesAndKeystore()
            val bioPref = preferencesRepository.biometricUnlockEnabled.first()
            val actualBio = bioPref && !reconciledAlias.isNullOrBlank() &&
                BiometricKeystoreManager.hasKeystoreKey(reconciledAlias) &&
                sessionManager.getActiveSlotIdOrNull() != VaultSessionManager.DECOY_SLOT
            val storedEmail = preferencesRepository.connectedGoogleAccount.first().trim()
            val hasRecoveryPwd = AutoCloudBackupKeyStore.hasRecoveryPassword(context)
            val autoEnabled = preferencesRepository.autoCloudBackupEnabled.first()
            val lastCloudStatus = preferencesRepository.autoCloudBackupStatus.first()
            val legacyShort = withContext(Dispatchers.IO) { computeIsCloudRecoveryLegacyShort() }
            val currentOta = otaUpdateManager.otaState.value
            val updateAvailable = currentOta is OtaState.UpdateAvailable ||
                currentOta is OtaState.ReadyToInstall ||
                currentOta is OtaState.NeedsUnknownSourcesPermission
            val bioSupported = BiometricKeystoreManager.canAuthenticate(context)
            _uiState.update {
                it.copy(
                    isBiometricsConfigured = actualBio,
                    isBiometricSupported = bioSupported,
                    connectedGoogleEmail = if (realSessionId() != null) storedEmail else "",
                    autoCloudBackupKeyConfigured = hasRecoveryPwd && realSessionId() != null,
                    isCloudRecoveryPasswordLegacyShort = legacyShort && realSessionId() != null,
                    autoCloudBackupEnabled = realSessionId() != null && autoEnabled,
                    lastCloudBackupStatusMessage = if (realSessionId() != null) lastCloudStatus.ifBlank { null } else null,
                    privacyMetrics = it.privacyMetrics.copy(
                        isBiometricEnabled = actualBio,
                        isUpdateAvailable = updateAvailable
                    )
                )
            }
        }
    }

    fun disableBiometrics() {
        if (realSessionId() == null) return
        viewModelScope.launch {
            repository.disableBiometricKey()
            preferencesRepository.clearBiometricPreferences()
            _uiState.update {
                it.copy(
                    isBiometricsConfigured = false,
                    privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = false)
                )
            }
        }
    }

    fun provisionDecoy(primaryPasswordChars: CharArray, decoyPasswordChars: CharArray, onComplete: ((Boolean, String?) -> Unit)? = null) {
        val expectedSessionId = realSessionId()
        if (expectedSessionId == null) {
            primaryPasswordChars.fill('\u0000')
            decoyPasswordChars.fill('\u0000')
            onComplete?.invoke(false, "Unlock the main vault to manage security settings.")
            return
        }
        viewModelScope.launch {
            try {
                val ok = repository.provisionDecoyVault(
                    primaryPasswordChars = primaryPasswordChars,
                    decoyPasswordChars = decoyPasswordChars,
                    expectedSessionId = expectedSessionId
                )
                if (ok) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        preferencesRepository.clearBiometricPreferences()
                    }
                }
                val sessionValid = if (ok) {
                    sessionManager.isSameOrRefreshedRealSession(expectedSessionId, expectedDecoyPolicy = true)
                } else {
                    sessionManager.getCurrentSessionId() == expectedSessionId
                }
                if (!sessionValid) {
                    withContext(Dispatchers.Main) { onComplete?.invoke(false, "Vault session changed. Please try again.") }
                    return@launch
                }
                if (ok) {
                    _uiState.update {
                        it.copy(
                            isDecoyPolicyConfigured = true,
                            isBiometricsConfigured = false,
                            privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = false)
                        )
                    }
                }
                loadActiveVaultItems()
                withContext(Dispatchers.Main) { onComplete?.invoke(ok, if (ok) null else "Check your primary password and use at least 12 characters for your decoy password.") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, VaultErrorMapper.mapVaultActionError(e)) }
            } finally {
                primaryPasswordChars.fill('\u0000')
                decoyPasswordChars.fill('\u0000')
            }
        }
    }

    fun disableDecoy(primaryPasswordChars: CharArray, onComplete: ((Boolean) -> Unit)? = null) {
        disableDecoyWithResult(primaryPasswordChars) { ok, _ ->
            onComplete?.invoke(ok)
        }
    }

    fun disableDecoyWithResult(primaryPasswordChars: CharArray, onComplete: ((Boolean, String?) -> Unit)? = null) {
        val expectedSessionId = realSessionId()
        if (expectedSessionId == null) {
            Arrays.fill(primaryPasswordChars, '\u0000')
            onComplete?.invoke(false, "Unlock the main vault to manage security settings.")
            return
        }
        viewModelScope.launch {
            try {
                val ok = repository.disableDecoyVault(
                    primaryPasswordChars = primaryPasswordChars,
                    expectedSessionId = expectedSessionId
                )
                val sessionValid = if (ok) {
                    sessionManager.isSameOrRefreshedRealSession(expectedSessionId, expectedDecoyPolicy = false)
                } else {
                    sessionManager.getCurrentSessionId() == expectedSessionId
                }
                if (!sessionValid) {
                    withContext(Dispatchers.Main) { onComplete?.invoke(false, "Vault session changed. Please try again.") }
                    return@launch
                }
                if (ok) {
                    _uiState.update {
                        it.copy(
                            isDecoyPolicyConfigured = false,
                            isBiometricsConfigured = false,
                            privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = false)
                        )
                    }
                }
                loadActiveVaultItems()
                withContext(Dispatchers.Main) {
                    onComplete?.invoke(ok, if (ok) null else "Failed to disable decoy: incorrect primary password")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, VaultErrorMapper.mapVaultActionError(e)) }
            } finally {
                Arrays.fill(primaryPasswordChars, '\u0000')
            }
        }
    }

    fun setTheme(theme: com.tpeditz.privatevault.v2.data.ThemePreference) {
        viewModelScope.launch {
            preferencesRepository.setTheme(theme)
            _uiState.update { it.copy(themePreference = theme) }
        }
    }

    // ============================================================================================
    // Cloud Backup & Snapshots
    // ============================================================================================

    private var pendingAutoPrepareJob: Job? = null

    fun authorizeGoogleDrive(
        email: String? = null,
        onResult: (GoogleDriveAuthHelper.DriveAuthState) -> Unit
    ) {
        viewModelScope.launch {
            if (realSessionId() == null) {
                onResult(GoogleDriveAuthHelper.DriveAuthState.Failed("Unlock your main vault to connect Google Drive."))
                return@launch
            }
            val targetEmail = email?.trim()?.takeIf { it.isNotBlank() }
                ?: preferencesRepository.connectedGoogleAccount.first().trim()
            val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, targetEmail)
            onResult(authState)
        }
    }

    fun onGoogleAccountConnected(email: String, onComplete: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                requireRealSession()
                val previousEmail = preferencesRepository.connectedGoogleAccount.first().trim()
                val cleanEmail = email.trim()
                if (previousEmail.isNotBlank() && !previousEmail.equals(cleanEmail, ignoreCase = true)) {
                    pendingAutoPrepareJob?.cancelAndJoin()
                    CloudBackupScheduler.cancelAllCloudWork(context)
                    CloudBackupScheduler.clearPendingSnapshots(context)
                }
                preferencesRepository.setConnectedGoogleAccount(cleanEmail)
                preferencesRepository.setAutoCloudBackupStatus("Connected to $cleanEmail")
                val autoEnabled = preferencesRepository.autoCloudBackupEnabled.first()
                if (autoEnabled && AutoCloudBackupKeyStore.hasRecoveryPassword(context)) {
                    val freq = preferencesRepository.cloudBackupFrequency.first()
                    val wifiOnly = preferencesRepository.cloudBackupWifiOnly.first()
                    CloudBackupScheduler.schedulePeriodicBackup(context, freq, wifiOnly)
                    preparePendingAutoCloudBackupIfNeeded(forceImmediateTrigger = false)
                }
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            connectedGoogleEmail = cleanEmail,
                            lastCloudBackupStatusMessage = "Connected to $cleanEmail"
                        )
                    }
                    onComplete?.invoke(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeVaultLogger.w("VaultViewModel", "Failed to persist Google account", e)
                withContext(Dispatchers.Main) { onComplete?.invoke(false) }
            }
        }
    }

    fun disconnectGoogleAccount(onComplete: (Boolean, String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                requireRealSession()
                pendingAutoPrepareJob?.cancelAndJoin()
                CloudBackupScheduler.cancelAllCloudWork(context)
                CloudBackupScheduler.clearPendingSnapshots(context)
                AutoCloudBackupKeyStore.clearRecoveryPassword(context)
                preferencesRepository.setAutoCloudBackupEnabled(false)
                preferencesRepository.setConnectedGoogleAccount("")
                preferencesRepository.setAutoCloudBackupStatus("Not connected")
                GoogleDriveAuthHelper.signOut(context)
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            connectedGoogleEmail = "",
                            autoCloudBackupEnabled = false,
                            autoCloudBackupKeyConfigured = false,
                            isCloudRecoveryPasswordLegacyShort = false,
                            lastCloudBackupStatusMessage = "Not connected",
                            privacyMetrics = it.privacyMetrics.copy(isAutoBackupEnabled = false)
                        )
                    }
                    onComplete(true, null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onComplete(false, VaultErrorMapper.mapCloudError(e)) }
            }
        }
    }

    fun configureAutomaticCloudBackup(
        enabled: Boolean,
        recoveryPasswordChars: CharArray?,
        onConsentRequired: ((PendingIntent) -> Unit)? = null,
        onComplete: (Boolean, String?) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                requireRealSession()
                if (enabled) {
                    val connectedEmail = preferencesRepository.connectedGoogleAccount.first().trim()
                    if (connectedEmail.isBlank()) {
                        return@launch withContext(Dispatchers.Main) {
                            onComplete(false, "Connect a Google account first.")
                        }
                    }
                    when (val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, connectedEmail)) {
                        is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                            withContext(Dispatchers.Main) {
                                onConsentRequired?.invoke(authState.pendingIntent)
                                onComplete(false, "Approve Google Drive permission to finish setup.")
                            }
                            return@launch
                        }
                        is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                            return@launch withContext(Dispatchers.Main) {
                                onComplete(false, authState.userMessage)
                            }
                        }
                        is GoogleDriveAuthHelper.DriveAuthState.Authorized -> Unit
                    }

                    if (recoveryPasswordChars != null) {
                        val policy = PasswordPolicy.validateNewPassword(recoveryPasswordChars, "Recovery password")
                        if (!policy.isValid) {
                            return@launch withContext(Dispatchers.Main) {
                                onComplete(false, policy.errorMessage ?: "Use at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters.")
                            }
                        }
                        when (val storeRes = AutoCloudBackupKeyStore.storeRecoveryPasswordResult(context, recoveryPasswordChars)) {
                            AutoCloudBackupKeyStore.StoreResult.Success -> Unit
                            is AutoCloudBackupKeyStore.StoreResult.Failure -> {
                                return@launch withContext(Dispatchers.Main) {
                                    onComplete(false, storeRes.userMessage)
                                }
                            }
                        }
                    } else if (!AutoCloudBackupKeyStore.hasRecoveryPassword(context)) {
                        return@launch withContext(Dispatchers.Main) {
                            onComplete(false, "Please enter a backup recovery password first.")
                        }
                    }
                    val freq = preferencesRepository.cloudBackupFrequency.first()
                    val wifiOnly = preferencesRepository.cloudBackupWifiOnly.first()
                    val legacyShort = computeIsCloudRecoveryLegacyShort()
                    preferencesRepository.setConnectedGoogleAccount(connectedEmail)
                    preferencesRepository.setAutoCloudBackupEnabled(true)
                    preferencesRepository.setAutoCloudBackupStatus("Automatic backup scheduled")
                    CloudBackupScheduler.schedulePeriodicBackup(context, freq, wifiOnly)
                    withContext(Dispatchers.Main) {
                        _uiState.update {
                            it.copy(
                                autoCloudBackupEnabled = true,
                                autoCloudBackupKeyConfigured = true,
                                isCloudRecoveryPasswordLegacyShort = legacyShort,
                                lastCloudBackupStatusMessage = "Automatic backup scheduled",
                                privacyMetrics = it.privacyMetrics.copy(isAutoBackupEnabled = true)
                            )
                        }
                        onComplete(true, null)
                    }
                    preparePendingAutoCloudBackupIfNeeded(forceImmediateTrigger = true)
                } else {
                    pendingAutoPrepareJob?.cancelAndJoin()
                    CloudBackupScheduler.cancelAllCloudWork(context)
                    CloudBackupScheduler.clearPendingSnapshots(context)
                    AutoCloudBackupKeyStore.clearRecoveryPassword(context)
                    preferencesRepository.setAutoCloudBackupEnabled(false)
                    preferencesRepository.setAutoCloudBackupStatus("Automatic backup turned off")
                    withContext(Dispatchers.Main) {
                        _uiState.update {
                            it.copy(
                                autoCloudBackupEnabled = false,
                                autoCloudBackupKeyConfigured = false,
                                isCloudRecoveryPasswordLegacyShort = false,
                                lastCloudBackupStatusMessage = "Automatic backup turned off",
                                privacyMetrics = it.privacyMetrics.copy(isAutoBackupEnabled = false)
                            )
                        }
                        onComplete(true, null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onComplete(false, VaultErrorMapper.mapCloudError(e)) }
            } finally {
                if (recoveryPasswordChars != null) {
                    Arrays.fill(recoveryPasswordChars, '\u0000')
                }
            }
        }
    }

    fun setCloudBackupFrequency(frequency: CloudBackupFrequency) {
        if (realSessionId() == null) return
        viewModelScope.launch(Dispatchers.IO) {
            preferencesRepository.setCloudBackupFrequency(frequency)
            _uiState.update { it.copy(cloudBackupFrequency = frequency) }
            if (preferencesRepository.autoCloudBackupEnabled.first() &&
                AutoCloudBackupKeyStore.hasRecoveryPassword(context)
            ) {
                val wifiOnly = preferencesRepository.cloudBackupWifiOnly.first()
                CloudBackupScheduler.schedulePeriodicBackup(context, frequency, wifiOnly)
            }
        }
    }

    fun setCloudBackupWifiOnly(wifiOnly: Boolean) {
        if (realSessionId() == null) return
        viewModelScope.launch(Dispatchers.IO) {
            preferencesRepository.setCloudBackupWifiOnly(wifiOnly)
            _uiState.update { it.copy(cloudBackupWifiOnly = wifiOnly) }
            if (preferencesRepository.autoCloudBackupEnabled.first() &&
                AutoCloudBackupKeyStore.hasRecoveryPassword(context)
            ) {
                val freq = preferencesRepository.cloudBackupFrequency.first()
                CloudBackupScheduler.schedulePeriodicBackup(context, freq, wifiOnly)
            }
        }
    }

    fun preparePendingAutoCloudBackupIfNeeded(forceImmediateTrigger: Boolean = false) {
        pendingAutoPrepareJob?.cancel()
        pendingAutoPrepareJob = viewModelScope.launch(Dispatchers.IO) {
            val session = sessionManager.getActiveSession() ?: return@launch
            if (session.slotId != VaultSessionManager.REAL_SLOT || session.isWiped) return@launch
            if (!preferencesRepository.autoCloudBackupEnabled.first()) return@launch
            val email = preferencesRepository.connectedGoogleAccount.first().trim()
            if (email.isBlank()) return@launch
            val recoveryPwd = AutoCloudBackupKeyStore.readRecoveryPasswordForRealSession(context, session)
            if (recoveryPwd == null) {
                preferencesRepository.setAutoCloudBackupStatus("Setup incomplete — set an automatic backup password")
                return@launch
            }
            try {
                val items = repository.getAllItemsForBackupOrThrow(session.sessionId)
                CloudBackupScheduler.stageEncryptedSnapshot(context, email) { fos ->
                    repository.createAuthoritativeStreamingBackup(
                        items = items,
                        backupPasswordChars = recoveryPwd,
                        outputStream = fos,
                        expectedSessionId = session.sessionId
                    )
                }
                val wifiOnly = preferencesRepository.cloudBackupWifiOnly.first()
                val freq = preferencesRepository.cloudBackupFrequency.first()
                val lastCloudMs = preferencesRepository.lastCloudBackupEpochMs.first()
                val intervalMs = CloudBackupScheduler.intervalDaysFor(freq) * 24L * 60L * 60L * 1000L
                val isOverdue = forceImmediateTrigger || lastCloudMs == 0L || (System.currentTimeMillis() - lastCloudMs >= intervalMs)
                if (isOverdue) {
                    preferencesRepository.setAutoCloudBackupStatus("Backup ready — waiting for network")
                    CloudBackupScheduler.triggerImmediatePendingUpload(context, wifiOnly)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.tpeditz.privatevault.v2.data.CorruptedVaultRecordsException) {
                SafeVaultLogger.w("VaultViewModel", "Pending auto backup aborted: unreadable records")
                preferencesRepository.setAutoCloudBackupStatus("Some vault items could not be read — backup not created")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeVaultLogger.w("VaultViewModel", "Pending auto backup staging failed", e)
                val isSpace = e.message?.contains("space", ignoreCase = true) == true ||
                    e.message?.contains("ENOSPC", ignoreCase = true) == true
                preferencesRepository.setAutoCloudBackupStatus(
                    if (isSpace) "Not enough storage space to prepare backup"
                    else "Could not prepare automatic backup — will retry"
                )
            } finally {
                Arrays.fill(recoveryPwd, '\u0000')
            }
        }
    }

    fun uploadCloudBackup(
        backupPasswordChars: CharArray?,
        onConsentRequired: ((PendingIntent) -> Unit)? = null,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val opId = cloudUploadOpSeq.incrementAndGet()
        activeCloudUploadOpId = opId
        fun completeCurrent(success: Boolean, message: String?) {
            deliverCurrentOperationResult(opId, activeCloudUploadOpId) { onComplete(success, message) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val tempBackupFile = File(context.cacheDir, "cloud_snapshot_${java.util.UUID.randomUUID()}.pvault")
            var resolvedChars: CharArray? = null
            var ownsResolvedChars = false
            var uploadCommitted = false
            try {
                val backupSessionId = requireRealSession()
                val activePwd = if (backupPasswordChars != null && backupPasswordChars.isNotEmpty()) {
                    val policy = PasswordPolicy.validateNewPassword(backupPasswordChars, "Cloud backup password")
                    if (!policy.isValid) {
                        return@launch withContext(Dispatchers.Main) {
                            completeCurrent(false, policy.errorMessage ?: "Use at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters.")
                        }
                    }
                    resolvedChars = backupPasswordChars
                    backupPasswordChars
                } else {
                    val unwrapped = AutoCloudBackupKeyStore.readRecoveryPasswordForRealSession(
                        context,
                        sessionManager.getActiveSession()
                    )
                        ?: return@launch withContext(Dispatchers.Main) {
                            completeCurrent(false, "Enter a backup password or configure an Automatic Backup recovery password first.")
                        }
                    ownsResolvedChars = true
                    resolvedChars = unwrapped
                    unwrapped
                }

                val email = preferencesRepository.connectedGoogleAccount.first().trim()
                if (email.isBlank()) {
                    return@launch withContext(Dispatchers.Main) {
                        completeCurrent(false, "Connect a Google account first.")
                    }
                }

                var token = when (val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)) {
                    is GoogleDriveAuthHelper.DriveAuthState.Authorized -> authState.accessToken
                    is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                        withContext(Dispatchers.Main) {
                            deliverCurrentOperationResult(opId, activeCloudUploadOpId) { onConsentRequired?.invoke(authState.pendingIntent) }
                            completeCurrent(false, "Approve Google Drive permission and try again.")
                        }
                        return@launch
                    }
                    is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                        return@launch withContext(Dispatchers.Main) {
                            completeCurrent(false, authState.userMessage)
                        }
                    }
                }

                val allItems = repository.getAllItemsForBackupOrThrow(backupSessionId)
                FileOutputStream(tempBackupFile).use { fos ->
                    repository.createAuthoritativeStreamingBackup(
                        items = allItems,
                        backupPasswordChars = activePwd,
                        outputStream = fos,
                        isCancelled = { !isActive || activeCloudUploadOpId != opId || realSessionId() != backupSessionId },
                        expectedSessionId = backupSessionId
                    )
                    fos.flush()
                    fos.fd.sync()
                }
                requireRealSession(backupSessionId)
                ensureActive()
                if (activeCloudUploadOpId != opId) throw CancellationException("Cloud backup superseded.")
                var res = googleDriveSyncManager.uploadBackupSnapshotFile(token, tempBackupFile)
                if (res is GoogleDriveSyncManager.SyncResult.Error && res.isAuthError) {
                    val refreshed = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)
                    if (refreshed is GoogleDriveAuthHelper.DriveAuthState.Authorized) {
                        token = refreshed.accessToken
                        requireRealSession(backupSessionId)
                        ensureActive()
                        if (activeCloudUploadOpId != opId) throw CancellationException("Cloud backup superseded.")
                        res = googleDriveSyncManager.uploadBackupSnapshotFile(token, tempBackupFile)
                    } else if (refreshed is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent) {
                        withContext(Dispatchers.Main) {
                            deliverCurrentOperationResult(opId, activeCloudUploadOpId) { onConsentRequired?.invoke(refreshed.pendingIntent) }
                            completeCurrent(false, "Approve Google Drive permission and try again.")
                        }
                        return@launch
                    }
                }
                val postSessionActive = realSessionId() == backupSessionId
                val currentEmail = preferencesRepository.connectedGoogleAccount.first().trim()
                if (activeCloudUploadOpId != opId) return@launch
                if (!postSessionActive || !currentEmail.equals(email, ignoreCase = true)) {
                    withContext(Dispatchers.Main) {
                        completeCurrent(false, "Vault session or connected Google account changed during cloud backup.")
                    }
                    return@launch
                }
                when (res) {
                    is GoogleDriveSyncManager.SyncResult.Success -> {
                        uploadCommitted = true
                        runCatching { preferencesRepository.recordCloudBackup() }
                        runCatching { preferencesRepository.setAutoCloudBackupStatus("Backed up to Google Drive") }
                        runCatching { loadActiveVaultItems() }
                        withContext(Dispatchers.Main) { completeCurrent(true, null) }
                    }
                    is GoogleDriveSyncManager.SyncResult.Error -> {
                        val friendly = if (res.isAuthError) {
                            "Reconnect your Google account to continue."
                        } else {
                            res.message
                        }
                        preferencesRepository.setAutoCloudBackupStatus("Last upload failed: $friendly")
                        withContext(Dispatchers.Main) { completeCurrent(false, friendly) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.tpeditz.privatevault.v2.data.CorruptedVaultRecordsException) {
                val msg = VaultErrorMapper.mapBackupExportError(e)
                if (activeCloudUploadOpId == opId) preferencesRepository.setAutoCloudBackupStatus(msg)
                withContext(Dispatchers.Main) { completeCurrent(false, msg) }
            } catch (e: Exception) {
                if (uploadCommitted) {
                    withContext(Dispatchers.Main) { completeCurrent(true, null) }
                } else {
                    val msg = if (e is IllegalArgumentException || e is IllegalStateException) {
                        VaultErrorMapper.mapBackupExportError(e)
                    } else {
                        VaultErrorMapper.mapCloudError(e)
                    }
                    if (activeCloudUploadOpId == opId) preferencesRepository.setAutoCloudBackupStatus("Last upload failed: $msg")
                    withContext(Dispatchers.Main) { completeCurrent(false, msg) }
                }
            } finally {
                tempBackupFile.delete()
                if (ownsResolvedChars && resolvedChars != null) {
                    Arrays.fill(resolvedChars, '\u0000')
                }
                backupPasswordChars?.let { Arrays.fill(it, '\u0000') }
            }
        }
    }

    fun downloadCloudSnapshot(
        fileId: String,
        onConsentRequired: ((PendingIntent) -> Unit)? = null,
        onDownloaded: (File?, String?) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val targetFile = File(context.cacheDir, "cloud_download_${java.util.UUID.randomUUID()}.pvault")
            try {
                val downloadSessionId = requireRealSession()
                val email = preferencesRepository.connectedGoogleAccount.first().trim()
                if (email.isBlank()) {
                    return@launch withContext(Dispatchers.Main) {
                        onDownloaded(null, "Connect a Google account first.")
                    }
                }
                var token = when (val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)) {
                    is GoogleDriveAuthHelper.DriveAuthState.Authorized -> authState.accessToken
                    is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                        withContext(Dispatchers.Main) {
                            onConsentRequired?.invoke(authState.pendingIntent)
                            onDownloaded(null, "Approve Google Drive permission and try again.")
                        }
                        return@launch
                    }
                    is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                        return@launch withContext(Dispatchers.Main) {
                            onDownloaded(null, authState.userMessage)
                        }
                    }
                }

                requireRealSession(downloadSessionId)
                var res = googleDriveSyncManager.downloadBackupSnapshotToFile(token, fileId, targetFile)
                if (res is GoogleDriveSyncManager.SyncResult.Error && res.isAuthError) {
                    val refreshed = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)
                    if (refreshed is GoogleDriveAuthHelper.DriveAuthState.Authorized) {
                        token = refreshed.accessToken
                        requireRealSession(downloadSessionId)
                        res = googleDriveSyncManager.downloadBackupSnapshotToFile(token, fileId, targetFile)
                    } else if (refreshed is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent) {
                        withContext(Dispatchers.Main) {
                            onConsentRequired?.invoke(refreshed.pendingIntent)
                            onDownloaded(null, "Approve Google Drive permission and try again.")
                        }
                        return@launch
                    }
                }
                requireRealSession(downloadSessionId)
                val currentEmail = preferencesRepository.connectedGoogleAccount.first().trim()
                if (!currentEmail.equals(email, ignoreCase = true)) {
                    runCatching { targetFile.delete() }
                    withContext(Dispatchers.Main) {
                        onDownloaded(null, "Connected Google account changed during download.")
                    }
                    return@launch
                }
                when (res) {
                    is GoogleDriveSyncManager.SyncResult.Success -> {
                        withContext(Dispatchers.Main) { onDownloaded(res.data, null) }
                    }
                    is GoogleDriveSyncManager.SyncResult.Error -> {
                        runCatching { targetFile.delete() }
                        withContext(Dispatchers.Main) { onDownloaded(null, res.message) }
                    }
                }
            } catch (e: CancellationException) {
                runCatching { targetFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { targetFile.delete() }
                withContext(Dispatchers.Main) { onDownloaded(null, VaultErrorMapper.mapCloudError(e)) }
            }
        }
    }

    fun queryCloudSnapshots(
        onConsentRequired: ((PendingIntent) -> Unit)? = null,
        onResult: (List<GoogleDriveSyncManager.CloudBackupMetadata>, String?) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val querySessionId = requireRealSession()
                val email = preferencesRepository.connectedGoogleAccount.first().trim()
                if (email.isBlank()) {
                    withContext(Dispatchers.Main) { onResult(emptyList(), "Connect a Google account first.") }
                    return@launch
                }
                var token = when (val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)) {
                    is GoogleDriveAuthHelper.DriveAuthState.Authorized -> authState.accessToken
                    is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                        withContext(Dispatchers.Main) {
                            onConsentRequired?.invoke(authState.pendingIntent)
                            onResult(emptyList(), "Approve Google Drive permission to list cloud backups.")
                        }
                        return@launch
                    }
                    is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                        withContext(Dispatchers.Main) { onResult(emptyList(), authState.userMessage) }
                        return@launch
                    }
                }
                var res = googleDriveSyncManager.queryCloudBackups(token)
                if (res is GoogleDriveSyncManager.SyncResult.Error && res.isAuthError) {
                    val refreshed = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)
                    if (refreshed is GoogleDriveAuthHelper.DriveAuthState.Authorized) {
                        token = refreshed.accessToken
                        requireRealSession(querySessionId)
                        res = googleDriveSyncManager.queryCloudBackups(token)
                    } else if (refreshed is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent) {
                        withContext(Dispatchers.Main) {
                            onConsentRequired?.invoke(refreshed.pendingIntent)
                            onResult(emptyList(), "Approve Google Drive permission to list cloud backups.")
                        }
                        return@launch
                    }
                }
                requireRealSession(querySessionId)
                when (res) {
                    is GoogleDriveSyncManager.SyncResult.Success -> {
                        withContext(Dispatchers.Main) { onResult(res.data, null) }
                    }
                    is GoogleDriveSyncManager.SyncResult.Error -> {
                        withContext(Dispatchers.Main) { onResult(emptyList(), res.message) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(emptyList(), VaultErrorMapper.mapCloudError(e)) }
            }
        }
    }

    fun deleteCloudSnapshot(fileId: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val expectedId = requireRealSession()
                val email = preferencesRepository.connectedGoogleAccount.first().trim()
                if (email.isBlank()) {
                    withContext(Dispatchers.Main) { onComplete(false) }
                    return@launch
                }
                val authState = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)
                var token = (authState as? GoogleDriveAuthHelper.DriveAuthState.Authorized)?.accessToken
                if (token != null) {
                    requireRealSession(expectedId)
                    var res = googleDriveSyncManager.deleteCloudBackup(token, fileId)
                    if (res is GoogleDriveSyncManager.SyncResult.Error && res.isAuthError) {
                        val refreshed = GoogleDriveAuthHelper.requestOrFetchDriveAccessToken(context, email)
                        if (refreshed is GoogleDriveAuthHelper.DriveAuthState.Authorized) {
                            token = refreshed.accessToken
                            requireRealSession(expectedId)
                            res = googleDriveSyncManager.deleteCloudBackup(token, fileId)
                        }
                    }
                    withContext(Dispatchers.Main) { onComplete(res is GoogleDriveSyncManager.SyncResult.Success) }
                } else {
                    withContext(Dispatchers.Main) { onComplete(false) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { onComplete(false) }
            }
        }
    }

    // ============================================================================================
    // Tools: Password Generator & Authenticator
    // ============================================================================================

    fun generatePassword(config: PasswordGeneratorEngine.GeneratorConfig): PasswordGeneratorEngine.GenerationResult {
        return PasswordGeneratorEngine.generate(config)
    }

    fun generatePassphrase(
        wordCount: Int = 4,
        separator: String = "-",
        capitalize: Boolean = true,
        includeNumber: Boolean = true
    ): String {
        return PasswordGeneratorEngine.generatePassphrase(wordCount, separator, capitalize, includeNumber)
    }

    fun saveAuthenticator(record: AuthenticatorRecord) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.saveItem(
                record.copy(updatedAtEpochMs = System.currentTimeMillis()),
                expectedSessionId = expectedSessionId
            )
        }
    }

    fun deleteAuthenticator(id: String) {
        launchSessionPinnedMutation { expectedSessionId ->
            repository.deleteItem(id, expectedSessionId = expectedSessionId)
        }
    }

    private fun startTotpTicker() {
        totpTickerJob?.cancel()
        totpTickerJob = viewModelScope.launch {
            while (isActive) {
                val epochSec = System.currentTimeMillis() / 1000L
                val rem = TotpEngine.getRemainingSeconds(epochSeconds = epochSec, periodSeconds = 30)
                _uiState.update { it.copy(totpRemainingSeconds = rem, totpEpochSeconds = epochSec) }
                delay(1000L)
            }
        }
    }

    // ============================================================================================
    // Local Portable Backup & Restore (Up to 2 GB)
    // ============================================================================================

    fun cancelBackup() {
        backupOpSeq.incrementAndGet()
        activeBackupOpId = 0L
        activeBackupJob?.cancel()
        activeBackupJob = null
        _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null) }
    }

    fun cancelRestore() {
        restoreOpSeq.incrementAndGet()
        activeRestoreOpId = 0L
        activeRestoreJob?.cancel()
        activeRestoreJob = null
        clearPendingRestore()
        _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null) }
    }

    fun dismissRestoreError() {
        _uiState.update { it.copy(pendingRestoreError = null) }
    }

    fun exportStreamingBackup(
        scope: BackupExportScope,
        passwordChars: CharArray,
        outputStream: OutputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onCleanupIncomplete: () -> Boolean = { true },
        onComplete: (Boolean, String?) -> Unit
    ) {
        val pwdValidation = PasswordPolicy.validateNewPassword(passwordChars, "Backup password")
        if (!pwdValidation.isValid) {
            runCatching { outputStream.close() }
            cleanupIncompleteDocumentExport(exportCompleted = false, deleteIncompleteOutput = onCleanupIncomplete)
            val msg = pwdValidation.errorMessage ?: "Use at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters for your new backup password."
            _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null, activeErrorMessage = msg) }
            onComplete(false, msg)
            return
        }
        activeBackupJob?.cancel()
        val opId = backupOpSeq.incrementAndGet()
        activeBackupOpId = opId
        fun completeCurrent(success: Boolean, message: String?) {
            deliverCurrentOperationResult(opId, activeBackupOpId) { onComplete(success, message) }
        }
        _uiState.update { it.copy(isLoading = true, backupProgressRatio = null, backupStatusMessage = "Preparing backup...", activeErrorMessage = null) }
        activeBackupJob = viewModelScope.launch(Dispatchers.IO) {
            var exportCompleted = false
            try {
                val expectedId = sessionManager.getCurrentSessionId() ?: error("Unlock your vault first.")
                val allItems = repository.getAllItemsForBackupOrThrow(expectedId)
                val filteredItems = filterItemsForBackupScope(allItems, scope)

                if (activeBackupOpId == opId) {
                    _uiState.update { it.copy(backupStatusMessage = "Encrypting and writing backup...") }
                }
                outputStream.use { os ->
                    repository.createAuthoritativeStreamingBackup(
                        items = filteredItems,
                        backupPasswordChars = passwordChars,
                        outputStream = os,
                        expectedSessionId = expectedId,
                        exportScope = scope,
                        isCancelled = { !isActive || activeBackupOpId != opId || sessionManager.getCurrentSessionId() != expectedId },
                        onProgress = { written, total ->
                            if (activeBackupOpId == opId && total > 0L) {
                                val ratio = (written.toFloat() / total.toFloat()).coerceIn(0f, 0.99f)
                                val pct = (ratio * 100).toInt().coerceAtMost(99)
                                _uiState.update {
                                    it.copy(
                                        backupProgressRatio = ratio,
                                        backupStatusMessage = "Backing up... $pct%"
                                    )
                                }
                                onProgress(written, total)
                            }
                        }
                    )
                    ensureActive()
                    if (activeBackupOpId != opId || sessionManager.getCurrentSessionId() != expectedId) {
                        throw CancellationException("Backup superseded or session changed.")
                    }
                    finalizeBackupOutput(os) { fileStream ->
                        val stat = android.system.Os.fstat(fileStream.fd)
                        if (android.system.OsConstants.S_ISREG(stat.st_mode)) {
                            fileStream.fd.sync()
                        }
                        // Pipe-backed SAF providers finalize via successful flush and close.
                    }
                }
                exportCompleted = true
                runCatching { preferencesRepository.recordLocalBackup(scope = scope) }
                withContext(Dispatchers.Main) {
                    if (activeBackupOpId == opId) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                backupProgressRatio = 1f,
                                backupStatusMessage = "Backup complete",
                                activeErrorMessage = null,
                                activeSnackbarMessage = "Backup saved successfully."
                            )
                        }
                    }
                    completeCurrent(true, null)
                }
            } catch (e: CancellationException) {
                SafeVaultLogger.i("Backup", "Backup cancelled by user")
                val cleaned = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    cleanupIncompleteDocumentExport(exportCompleted, onCleanupIncomplete)
                }
                if (exportCompleted) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeBackupOpId == opId) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    backupProgressRatio = 1f,
                                    backupStatusMessage = "Backup complete",
                                    activeSnackbarMessage = "Backup saved successfully."
                                )
                            }
                        }
                        completeCurrent(true, null)
                    }
                } else {
                    val msg = if (cleaned == false) {
                        "Backup cancelled. An incomplete file may remain at the chosen location."
                    } else {
                        "Backup cancelled."
                    }
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeBackupOpId == opId) {
                            _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null) }
                        }
                        completeCurrent(false, msg)
                    }
                }
            } catch (e: Exception) {
                SafeVaultLogger.e("Backup", "Export failed", e)
                if (exportCompleted) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeBackupOpId == opId) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    backupProgressRatio = 1f,
                                    backupStatusMessage = "Backup complete",
                                    activeSnackbarMessage = "Backup saved successfully."
                                )
                            }
                        }
                        completeCurrent(true, null)
                    }
                } else {
                    val cleaned = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        cleanupIncompleteDocumentExport(exportCompleted = false, deleteIncompleteOutput = onCleanupIncomplete)
                    }
                    val baseMsg = VaultErrorMapper.mapBackupExportError(e)
                    val friendly = if (cleaned == false) {
                        "$baseMsg An incomplete file may remain at the chosen location."
                    } else {
                        baseMsg
                    }
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeBackupOpId == opId) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    backupProgressRatio = null,
                                    backupStatusMessage = null,
                                    activeErrorMessage = friendly
                                )
                            }
                        }
                        completeCurrent(false, friendly)
                    }
                }
            } finally {
                if (activeBackupOpId == opId) {
                    activeBackupJob = null
                }
                runCatching { outputStream.close() }
                Arrays.fill(passwordChars, '\u0000')
            }
        }
    }

    fun inspectBackupForRestore(
        inputStream: InputStream,
        passwordChars: CharArray,
        onResult: (BackupPayload?, String?) -> Unit
    ) {
        activeRestoreJob?.cancel()
        val opId = restoreOpSeq.incrementAndGet()
        activeRestoreOpId = opId
        fun resultCurrent(payload: BackupPayload?, message: String?) {
            deliverCurrentOperationResult(opId, activeRestoreOpId) { onResult(payload, message) }
        }
        _uiState.update {
            it.copy(
                isLoading = true,
                backupProgressRatio = null,
                backupStatusMessage = "Reading and verifying backup...",
                pendingRestoreError = null,
                pendingRestorePayload = null
            )
        }
        val initialSessionId = sessionManager.getCurrentSessionId()
        val stagingDir = File(context.cacheDir, "restore_staging_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val bis = BufferedInputStream(inputStream)
        activeRestoreJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                ensureActive()
                val hadInitializedVault = repository.isVaultInitialized()
                if (hadInitializedVault && initialSessionId == null) {
                    throw IllegalStateException("Vault is locked. Unlock before inspecting a backup.")
                }
                val headerBuf = ByteArray(8)
                bis.mark(16)
                var headerBytesRead = 0
                while (headerBytesRead < headerBuf.size) {
                    val r = bis.read(headerBuf, headerBytesRead, headerBuf.size - headerBytesRead)
                    if (r <= 0) break
                    headerBytesRead += r
                }
                bis.reset()
                if (headerBytesRead < 8) {
                    throw IllegalArgumentException("Invalid backup magic header.")
                }

                val isCancelledCheck = {
                    !isActive || activeRestoreOpId != opId || (hadInitializedVault && sessionManager.getCurrentSessionId() != initialSessionId)
                }
                val progressCallback: (Long, Long) -> Unit = { readBytes, totalBytes ->
                    if (activeRestoreOpId == opId && totalBytes > 0L) {
                        val ratio = (readBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                        val pct = (ratio * 100).toInt().coerceAtMost(99)
                        _uiState.update {
                            it.copy(
                                backupProgressRatio = ratio,
                                backupStatusMessage = "Verifying backup... $pct%"
                            )
                        }
                    }
                }

                val staged = if (EncryptedBackupV2Engine.isSupportedBackup(headerBuf)) {
                    EncryptedBackupV2Engine.inspectAndStageBackup(
                        inputStream = bis,
                        backupPasswordChars = passwordChars,
                        stagingDir = stagingDir,
                        isCancelled = isCancelledCheck,
                        onProgress = progressCallback
                    )
                } else if (LegacyV1BackupReader.isLegacyV1Backup(headerBuf)) {
                    LegacyV1BackupReader.inspectAndStageLegacyBackup(
                        inputStream = bis,
                        backupPasswordChars = passwordChars,
                        stagingDir = stagingDir,
                        isCancelled = isCancelledCheck,
                        onProgress = progressCallback
                    )
                } else {
                    throw IllegalArgumentException("Invalid backup magic header.")
                }
                ensureActive()
                if (activeRestoreOpId != opId) {
                    stagingDir.deleteRecursively()
                    throw CancellationException("Restore inspection superseded.")
                }
                if (hadInitializedVault && sessionManager.getCurrentSessionId() != initialSessionId) {
                    throw IllegalStateException("Session changed before backup staging completed.")
                }

                withContext(Dispatchers.Main) {
                    if (activeRestoreOpId == opId) {
                        currentStagedRestore?.stagingDir?.takeIf { it.absolutePath != staged.stagingDir.absolutePath }?.deleteRecursively()
                        currentStagedRestore = staged
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                backupProgressRatio = null,
                                backupStatusMessage = null,
                                pendingRestorePayload = staged.payload,
                                pendingRestoreError = null
                            )
                        }
                    } else {
                        stagingDir.deleteRecursively()
                    }
                    resultCurrent(staged.payload, null)
                }
            } catch (e: CancellationException) {
                SafeVaultLogger.i("Restore", "Restore inspection cancelled")
                stagingDir.deleteRecursively()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    if (activeRestoreOpId == opId) {
                        _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null) }
                    }
                    resultCurrent(null, "Restore cancelled")
                }
            } catch (e: Exception) {
                SafeVaultLogger.w("Restore", "Failed to decrypt backup", e)
                stagingDir.deleteRecursively()
                val friendly = VaultErrorMapper.mapRestoreError(e)
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    if (activeRestoreOpId == opId) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                backupProgressRatio = null,
                                backupStatusMessage = null,
                                pendingRestoreError = friendly
                            )
                        }
                    }
                    resultCurrent(null, friendly.message)
                }
            } finally {
                if (activeRestoreOpId == opId) {
                    activeRestoreJob = null
                }
                runCatching { bis.close() }
                Arrays.fill(passwordChars, '\u0000')
            }
        }
    }

    fun confirmRestore(mode: RestoreMode, onComplete: (Boolean) -> Unit) {
        val expectedSessionId = sessionManager.getCurrentSessionId() ?: run {
            _uiState.update {
                it.copy(pendingRestoreError = VaultErrorMapper.mapRestoreError(IllegalStateException("Vault is locked.")))
            }
            onComplete(false)
            return
        }
        val staged = currentStagedRestore
        if (staged == null || !staged.stagingDir.isDirectory || _uiState.value.pendingRestorePayload == null) {
            clearPendingRestore()
            _uiState.update { it.copy(pendingRestoreError = restoreReselectError()) }
            onComplete(false)
            return
        }
        if (mode == RestoreMode.REPLACE_ACTIVE_VAULT && staged.payload.isPartialCategoryBackup) {
            val friendly = VaultErrorMapper.mapRestoreError(
                IllegalArgumentException(
                    "Replace Active Vault is not allowed for partial category backups (${staged.payload.scopeDisplayLabel})."
                )
            )
            _uiState.update { it.copy(pendingRestoreError = friendly) }
            onComplete(false)
            return
        }
        activeRestoreJob?.cancel()
        val opId = restoreOpSeq.incrementAndGet()
        activeRestoreOpId = opId
        fun completeCurrent(success: Boolean) {
            deliverCurrentOperationResult(opId, activeRestoreOpId) { onComplete(success) }
        }
        _uiState.update { it.copy(isLoading = true, backupProgressRatio = null, backupStatusMessage = "Restoring vault items...", pendingRestoreError = null) }
        activeRestoreJob = viewModelScope.launch(Dispatchers.IO) {
            var committed = false
            try {
                ensureActive()
                if (activeRestoreOpId != opId || sessionManager.getCurrentSessionId() != expectedSessionId) {
                    throw IllegalStateException("Session changed during restore.")
                }
                repository.commitRestore(
                    staged = staged,
                    mode = mode,
                    isCancelled = { !isActive || activeRestoreOpId != opId || sessionManager.getCurrentSessionId() != expectedSessionId },
                    allowUnknownScopeReplace = true
                )
                committed = true
                if (activeRestoreOpId == opId) {
                    currentStagedRestore = null
                }
                runCatching { loadActiveVaultItems() }
                withContext(Dispatchers.Main) {
                    if (activeRestoreOpId == opId) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                backupProgressRatio = null,
                                backupStatusMessage = null,
                                pendingRestorePayload = null,
                                pendingRestoreError = null,
                                activeSnackbarMessage = "Vault restored successfully"
                            )
                        }
                    }
                    completeCurrent(true)
                }
            } catch (e: CancellationException) {
                SafeVaultLogger.i("Restore", "Restore commit cancelled")
                if (committed) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        completeCurrent(true)
                    }
                } else {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeRestoreOpId == opId) {
                            invalidateMissingRestoreStage(staged)
                            _uiState.update { it.copy(isLoading = false, backupProgressRatio = null, backupStatusMessage = null) }
                        }
                        completeCurrent(false)
                    }
                }
            } catch (e: Exception) {
                SafeVaultLogger.e("Restore", "Restore commit failed", e)
                if (committed) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        completeCurrent(true)
                    }
                } else {
                    val friendly = VaultErrorMapper.mapRestoreError(e)
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeRestoreOpId == opId) {
                            val stageLost = invalidateMissingRestoreStage(staged)
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    backupProgressRatio = null,
                                    backupStatusMessage = null,
                                    pendingRestoreError = if (stageLost) restoreReselectError() else friendly
                                )
                            }
                        }
                        completeCurrent(false)
                    }
                }
            } finally {
                if (activeRestoreOpId == opId) {
                    activeRestoreJob = null
                }
            }
        }
    }

    fun createVaultAndCommitRestore(
        masterPasswordChars: CharArray,
        mode: RestoreMode? = null,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val staged = currentStagedRestore
        if (staged == null || !staged.stagingDir.isDirectory || _uiState.value.pendingRestorePayload == null) {
            clearPendingRestore()
            _uiState.update { it.copy(pendingRestoreError = restoreReselectError()) }
            Arrays.fill(masterPasswordChars, '\u0000')
            onComplete(false, restoreReselectError().message)
            return
        }
        val pwdPolicy = PasswordPolicy.validateNewPassword(masterPasswordChars, "Master password")
        if (!pwdPolicy.isValid) {
            onComplete(false, pwdPolicy.errorMessage ?: "Use at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters for your new master password.")
            return
        }
        val effectiveMode = mode ?: if (staged.payload.isVerifiedFullBackup) {
            RestoreMode.REPLACE_ACTIVE_VAULT
        } else {
            RestoreMode.MERGE_KEEP_NEWEST
        }
        activeRestoreJob?.cancel()
        val opId = restoreOpSeq.incrementAndGet()
        activeRestoreOpId = opId
        fun completeCurrent(success: Boolean, message: String?) {
            deliverCurrentOperationResult(opId, activeRestoreOpId) { onComplete(success, message) }
        }
        _uiState.update { it.copy(isLoading = true, backupProgressRatio = null, backupStatusMessage = "Initializing vault and restoring data...", pendingRestoreError = null) }
        activeRestoreJob = viewModelScope.launch(Dispatchers.IO) {
            var vaultAndRestoreCommitted = false
            try {
                ensureActive()
                val res = repository.initializeVaultAndCommitRestore(
                    masterPasswordChars = masterPasswordChars,
                    staged = staged,
                    mode = effectiveMode,
                    isCancelled = { !isActive || activeRestoreOpId != opId }
                )
                if (res !is AuthResult.Success) {
                    val errMsg = (res as? AuthResult.Error)?.message ?: "Failed to initialize vault."
                    withContext(Dispatchers.Main) {
                        if (activeRestoreOpId == opId) {
                            _uiState.update { it.copy(isLoading = false, backupStatusMessage = null) }
                        }
                        completeCurrent(false, errMsg)
                    }
                    return@launch
                }
                vaultAndRestoreCommitted = true
                if (activeRestoreOpId == opId) {
                    currentStagedRestore = null
                }
                runCatching { loadActiveVaultItems() }
                val isBiometricAvailable = BiometricKeystoreManager.hasKeystoreKey()
                withContext(Dispatchers.Main) {
                    if (activeRestoreOpId == opId) {
                        _uiState.update {
                            it.copy(
                                isVaultInitialized = true,
                                isUnlocked = true,
                                activeSlotId = 0,
                                pendingRestorePayload = null,
                                pendingRestoreError = null,
                                isLoading = false,
                                backupProgressRatio = null,
                                backupStatusMessage = null,
                                isBiometricsConfigured = isBiometricAvailable,
                                activeSnackbarMessage = "Vault initialized and restored successfully"
                            )
                        }
                    }
                    completeCurrent(true, null)
                }
            } catch (e: CancellationException) {
                SafeVaultLogger.i("Restore", "Create vault and restore cancelled")
                if (vaultAndRestoreCommitted) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        completeCurrent(true, null)
                    }
                } else {
                    val stillInitialized = runCatching { repository.isVaultInitialized() }.getOrDefault(false)
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeRestoreOpId == opId) {
                            invalidateMissingRestoreStage(staged)
                            _uiState.update {
                                it.copy(
                                    isVaultInitialized = stillInitialized,
                                    isLoading = false,
                                    backupProgressRatio = null,
                                    backupStatusMessage = null
                                )
                            }
                        }
                        completeCurrent(false, if (!staged.stagingDir.isDirectory) restoreReselectError().message else "Restore cancelled")
                    }
                }
            } catch (e: Exception) {
                SafeVaultLogger.e("Restore", "Create vault and restore failed", e)
                if (vaultAndRestoreCommitted) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        completeCurrent(true, null)
                    }
                } else {
                    val friendly = VaultErrorMapper.mapRestoreError(e)
                    val stillInitialized = runCatching { repository.isVaultInitialized() }.getOrDefault(false)
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        if (activeRestoreOpId == opId) {
                            invalidateMissingRestoreStage(staged)
                            _uiState.update {
                                it.copy(
                                    isVaultInitialized = stillInitialized,
                                    isLoading = false,
                                    backupProgressRatio = null,
                                    backupStatusMessage = null,
                                    pendingRestoreError = if (!staged.stagingDir.isDirectory) restoreReselectError() else friendly
                                )
                            }
                        }
                        completeCurrent(false, if (!staged.stagingDir.isDirectory) restoreReselectError().message else friendly.message)
                    }
                }
            } finally {
                Arrays.fill(masterPasswordChars, '\u0000')
                if (activeRestoreOpId == opId) {
                    activeRestoreJob = null
                }
            }
        }
    }

    private fun restoreReselectError() = VaultErrorMapper.FriendlyRestoreError(
        kind = VaultErrorMapper.RestoreErrorKind.FILE_UNACCESSIBLE,
        title = "Choose your backup again",
        message = "The temporary restore files are no longer available. Select your original backup again to retry.",
        canChooseAnotherFile = true
    )

    private fun invalidateMissingRestoreStage(staged: StagedBackupRestore): Boolean {
        if (staged.stagingDir.isDirectory) return false
        if (currentStagedRestore === staged) {
            currentStagedRestore = null
            _uiState.update {
                it.copy(pendingRestorePayload = null, pendingRestoreError = restoreReselectError())
            }
        }
        return true
    }

    fun clearPendingRestore() {
        currentStagedRestore?.stagingDir?.deleteRecursively()
        currentStagedRestore = null
        _uiState.update {
            it.copy(
                pendingRestorePayload = null,
                pendingRestoreError = null,
                backupProgressRatio = null,
                backupStatusMessage = null
            )
        }
    }

    fun changeMasterPassword(
        currentPasswordChars: CharArray,
        newPasswordChars: CharArray,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val expectedSessionId = sessionManager.getCurrentSessionId()
        val isRealSlot = expectedSessionId != null && realSessionId() == expectedSessionId
        if (expectedSessionId == null) {
            Arrays.fill(currentPasswordChars, '\u0000')
            Arrays.fill(newPasswordChars, '\u0000')
            onComplete(false, "Vault is locked.")
            return
        }
        val policy = PasswordPolicy.validateNewPassword(newPasswordChars, "Vault password")
        if (!policy.isValid) {
            Arrays.fill(currentPasswordChars, '\u0000')
            Arrays.fill(newPasswordChars, '\u0000')
            onComplete(false, policy.errorMessage ?: "Use at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val success = repository.changeMasterPassword(
                    currentPasswordChars = currentPasswordChars,
                    newPasswordChars = newPasswordChars,
                    expectedSessionId = expectedSessionId
                )
                if (success && isRealSlot) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        preferencesRepository.clearBiometricPreferences()
                    }
                }
                if (sessionManager.getCurrentSessionId() != expectedSessionId) {
                    withContext(Dispatchers.Main) { onComplete(false, "Vault session changed. Please try again.") }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    if (success) {
                        if (isRealSlot) {
                            _uiState.update {
                                it.copy(
                                    isBiometricsConfigured = false,
                                    privacyMetrics = it.privacyMetrics.copy(isBiometricEnabled = false)
                                )
                            }
                        }
                        onComplete(true, null)
                    } else {
                        onComplete(false, "Current password is incorrect.")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onComplete(false, VaultErrorMapper.mapVaultActionError(e)) }
            } finally {
                Arrays.fill(currentPasswordChars, '\u0000')
                Arrays.fill(newPasswordChars, '\u0000')
            }
        }
    }

    private fun recomputeControlCenterPolicyUi() {
        val snapshot = _policySnapshot.value
        val now = System.currentTimeMillis()
        val flags = PolicyEvaluator.effectiveFeatureFlags(snapshot, now)
        val betaOptIn = _uiState.value.betaChannelOptIn
        val effectiveAnnouncements = PolicyEvaluator.selectEffectiveAnnouncements(
            snapshot = snapshot,
            currentVersionCode = BuildConfig.VERSION_CODE,
            betaChannelOptIn = betaOptIn,
            dismissedOnceIds = lastDismissedOnceAnnouncementIds,
            sessionDismissedRepeatIds = _sessionDismissedRepeatAnnouncementIds.value,
            nowEpochMs = now
        )
        val banners = effectiveAnnouncements.filter { it.presentation == AnnouncementPresentation.BANNER }
        val activeDialog = effectiveAnnouncements.firstOrNull { it.presentation == AnnouncementPresentation.DIALOG }
        val feedbackState = PolicyFeedbackState(
            isSupportedByBuild = BuildConfig.FEEDBACK_SUBMISSION_ENABLED,
            isEnabledByServer = flags.feedbackEnabled,
            isMaintenanceActive = flags.onlineMaintenance
        )
        _uiState.update {
            it.copy(
                betaEnrollmentAllowed = flags.betaEnrollmentEnabled,
                onlineMaintenanceActive = flags.onlineMaintenance,
                otaCheckIntervalHours = if (snapshot != null) flags.updateCheckIntervalHours else it.otaCheckIntervalHours,
                activeAnnouncements = banners,
                activeDialogAnnouncement = activeDialog,
                feedbackState = feedbackState
            )
        }
    }

    fun setBetaChannelOptIn(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setBetaChannelOptIn(enabled)
            if (enabled) {
                otaUpdateManager.syncPolicySnapshot(forceRefresh = true)
                    ?.anySnapshotForDisplay
                    ?.let { _policySnapshot.value = it }
                recomputeControlCenterPolicyUi()
            }
        }
    }

    fun dismissAnnouncement(announcement: AnnouncementRecord) {
        viewModelScope.launch {
            when (announcement.repeatMode) {
                AnnouncementRepeatMode.ONCE -> {
                    preferencesRepository.dismissAnnouncementId(announcement.id)
                }

                AnnouncementRepeatMode.REPEAT -> {
                    _sessionDismissedRepeatAnnouncementIds.value =
                        _sessionDismissedRepeatAnnouncementIds.value + announcement.id
                    recomputeControlCenterPolicyUi()
                }
            }
        }
    }

    fun clearFeedbackSubmissionResult() {
        _uiState.update { it.copy(feedbackSubmissionResult = null) }
    }

    fun submitFeedback(
        category: String,
        message: String,
        contact: String?,
        consentChecked: Boolean,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (!feedbackSubmitInFlight.compareAndSet(false, true)) {
            onComplete(false, "Feedback is already being sent. Please wait.")
            return
        }
        val state = _uiState.value.feedbackState
        if (!state.isSubmissionAllowed) {
            feedbackSubmitInFlight.set(false)
            _uiState.update { it.copy(isSubmittingFeedback = false) }
            onComplete(
                false,
                state.disabledReason ?: "Feedback is currently unavailable."
            )
            return
        }
        _uiState.update {
            it.copy(
                isSubmittingFeedback = true,
                feedbackSubmissionResult = null
            )
        }
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        fun settleAttempt(ok: Boolean, resultMessage: String) {
            if (settled.compareAndSet(false, true)) {
                feedbackSubmitInFlight.set(false)
                _uiState.update {
                    it.copy(
                        isSubmittingFeedback = false,
                        feedbackSubmissionResult = if (sessionManager.isUnlocked()) {
                            FeedbackSubmissionResult(
                                id = feedbackResultSeq.incrementAndGet(),
                                isSuccess = ok,
                                message = resultMessage
                            )
                        } else {
                            null
                        }
                    )
                }
                onComplete(ok, resultMessage)
            }
        }
        val job = viewModelScope.launch {
            try {
                when (val res = feedbackClient.submitFeedback(category, message, contact, consentChecked)) {
                    is SupabaseFeedbackClient.SubmitResult.Accepted -> {
                        settleAttempt(true, "Feedback sent. Thank you.")
                    }

                    is SupabaseFeedbackClient.SubmitResult.Rejected -> {
                        settleAttempt(false, res.message)
                    }

                    is SupabaseFeedbackClient.SubmitResult.NetworkError -> {
                        settleAttempt(false, res.message)
                    }
                }
            } catch (e: CancellationException) {
                settleAttempt(false, "Feedback submission was cancelled.")
                throw e
            } catch (e: Exception) {
                settleAttempt(false, VaultErrorMapper.mapVaultActionError(e))
            } finally {
                settleAttempt(false, "Unable to send feedback right now. Please try again.")
            }
        }
        submitFeedbackJob = job
        if (job.isCancelled) {
            settleAttempt(false, "Feedback submission was cancelled.")
        }
        job.invokeOnCompletion { cause ->
            if (!settled.get()) {
                val fallbackMsg = if (cause is CancellationException) {
                    "Feedback submission was cancelled."
                } else {
                    "Unable to send feedback right now. Please try again."
                }
                val mainLooper = runCatching { android.os.Looper.getMainLooper() }.getOrNull()
                if (mainLooper != null && mainLooper.thread !== Thread.currentThread()) {
                    android.os.Handler(mainLooper).post { settleAttempt(false, fallbackMsg) }
                } else {
                    settleAttempt(false, fallbackMsg)
                }
            }
        }
    }

    fun notifyFeedbackStatus(message: String) {
        _uiState.update { it.copy(activeSnackbarMessage = message) }
    }

    /**
     * Called on activity resume, result from Android Settings, and vault unlock.
     * Recover the current download before considering a new network request.
     */
    fun refreshOtaOnForeground() {
        if (!otaForeground || foregroundOtaJob?.isActive == true) return
        foregroundOtaJob = viewModelScope.launch {
            otaUpdateManager.recheckInstallPermissionAndVerifyCandidate()
            if (!otaForeground || !_uiState.value.isUnlocked) return@launch

            val previousInterval = preferencesRepository.effectiveOtaCheckIntervalHours.first()
            val syncResult = otaUpdateManager.syncPolicySnapshot(forceRefresh = false)
            val displaySnapshot = syncResult?.anySnapshotForDisplay
            if (displaySnapshot != null) {
                _policySnapshot.value = displaySnapshot
                if (syncResult is PolicySyncResult.Fresh) {
                    val targetInterval = AllowlistedFeatureFlags.clampIntervalHours(
                        displaySnapshot.featureFlags.updateCheckIntervalHours
                    )
                    if (targetInterval != previousInterval) {
                        preferencesRepository.setEffectiveOtaCheckIntervalHours(targetInterval)
                        if (preferencesRepository.automaticOtaCheckEnabled.first()) {
                            OtaPolicyScheduler.schedulePeriodicPolicyCheck(context, targetInterval)
                        }
                    }
                }
            }

            if (BuildConfig.DEBUG) return@launch
            if (!preferencesRepository.automaticOtaCheckEnabled.first()) return@launch
            val effectiveFlags = PolicyEvaluator.effectiveFeatureFlags(_policySnapshot.value, System.currentTimeMillis())
            if (effectiveFlags.onlineMaintenance) return@launch
            val current = otaUpdateManager.otaState.value
            if (current.isPendingInstallation || current is OtaState.Downloading || current is OtaState.Verifying || current is OtaState.Checking) {
                return@launch
            }
            val now = SystemClock.elapsedRealtime()
            val last = lastAutomaticOtaAttemptElapsed
            if (last != null && now - last < 15 * 60 * 1000L) return@launch
            lastAutomaticOtaAttemptElapsed = now
            val result = otaUpdateManager.checkForUpdates(isUserInitiated = false)
            otaUpdateManager.currentCachedPolicySnapshot()?.let { _policySnapshot.value = it }
            if (result is OtaState.UpdateAvailable || result is OtaState.UpToDate) {
                runCatching { preferencesRepository.setLastOtaCheckEpochMs() }
            }
        }
    }

    fun setAutomaticOtaCheckEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAutomaticOtaCheckEnabled(enabled)
            if (enabled) {
                val interval = preferencesRepository.effectiveOtaCheckIntervalHours.first()
                OtaPolicyScheduler.schedulePeriodicPolicyCheck(context, interval)
                lastAutomaticOtaAttemptElapsed = null
                refreshOtaOnForeground()
            } else {
                OtaPolicyScheduler.cancelPeriodicPolicyCheck(context)
                otaUpdateManager.dismissUpdatePrompt()
            }
        }
    }

    fun checkForUpdates(manual: Boolean = true) {
        viewModelScope.launch {
            val recovered = otaUpdateManager.recheckInstallPermissionAndVerifyCandidate()
            if (recovered.isPendingInstallation) return@launch
            val result = otaUpdateManager.checkForUpdates(isUserInitiated = manual)
            _policySnapshot.value = otaUpdateManager.currentCachedPolicySnapshot()
            if (result is OtaState.UpdateAvailable || result is OtaState.UpToDate) {
                lastAutomaticOtaAttemptElapsed = SystemClock.elapsedRealtime()
                runCatching { preferencesRepository.setLastOtaCheckEpochMs() }
            }
        }
    }

    fun dismissUpdateReminder() {
        otaUpdateManager.dismissUpdatePrompt()
        _showPendingUpdateReminder.value = false
    }

    fun rearmPendingUpdateReminder() {
        _showPendingUpdateReminder.value = true
    }

    fun startUpdateDownload(manifest: com.tpeditz.privatevault.v2.ota.UpdateManifest) {
        _showPendingUpdateReminder.value = true
        viewModelScope.launch {
            otaUpdateManager.startDownload(manifest)
        }
    }

    fun cancelUpdateDownload() {
        otaUpdateManager.cancelActiveDownload()
    }

    fun launchPackageInstaller(apkFile: File) {
        if (installUpdateJob?.isActive == true) return
        installUpdateJob = viewModelScope.launch {
            otaUpdateManager.launchPackageInstaller(apkFile)
        }
    }

    // ============================================================================================
    // Search & Filters
    // ============================================================================================

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setSelectedFolder(folderId: String?) {
        _uiState.update { it.copy(selectedFolderId = folderId) }
    }

    fun setFilterFavoritesOnly(enabled: Boolean) {
        _uiState.update { it.copy(filterFavoritesOnly = enabled) }
    }

    fun setFilterArchivedOnly(enabled: Boolean) {
        _uiState.update { it.copy(filterArchivedOnly = enabled) }
    }

    fun setFilterTrashOnly(enabled: Boolean) {
        _uiState.update { it.copy(filterTrashOnly = enabled) }
    }

    override fun onCleared() {
        editorDrafts.clear()
        super.onCleared()
        backgroundAutoLockJob?.cancel()
        clearVolatileThumbnailCache()
        cancelBackup()
        cancelRestore()
    }

    // Factory
    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext as? com.tpeditz.privatevault.v2.PrivateVaultApplication
                ?: com.tpeditz.privatevault.v2.PrivateVaultApplication.instance
            return VaultViewModel(
                context = app,
                repository = app.repository,
                sessionManager = app.sessionManager,
                preferencesRepository = app.preferencesRepository,
                clipboardManager = app.clipboardManager,
                otaUpdateManager = app.otaUpdateManager,
                googleDriveSyncManager = app.googleDriveSyncManager
            ) as T
        }
    }
}
