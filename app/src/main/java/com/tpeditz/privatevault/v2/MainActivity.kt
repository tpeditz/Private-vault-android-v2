package com.tpeditz.privatevault.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.tpeditz.privatevault.v2.ui.SelectionScope
import java.io.File
import java.io.FileInputStream
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tpeditz.privatevault.v2.data.BackupExportScope
import com.tpeditz.privatevault.v2.data.RestoreMode
import com.tpeditz.privatevault.v2.security.BiometricKeystoreManager
import com.tpeditz.privatevault.v2.security.OfflinePasswordStrengthEstimator
import com.tpeditz.privatevault.v2.security.PasswordPolicy
import com.tpeditz.privatevault.v2.sync.GoogleDriveAuthHelper
import com.tpeditz.privatevault.v2.ui.PrimaryTab
import com.tpeditz.privatevault.v2.ui.SecondaryDestination
import com.tpeditz.privatevault.v2.ui.VaultViewModel
import com.tpeditz.privatevault.v2.ui.screens.AboutScreen
import com.tpeditz.privatevault.v2.ui.screens.BackupRestoreScreen
import com.tpeditz.privatevault.v2.ui.screens.CloudBackupScreen
import com.tpeditz.privatevault.v2.ui.screens.DocumentViewerScreen
import com.tpeditz.privatevault.v2.ui.screens.FeedbackScreen
import com.tpeditz.privatevault.v2.ui.screens.HomeScreen
import com.tpeditz.privatevault.v2.ui.screens.LinkEditorScreen
import com.tpeditz.privatevault.v2.ui.screens.MediaScreen
import com.tpeditz.privatevault.v2.ui.screens.MediaViewerScreen
import com.tpeditz.privatevault.v2.ui.screens.NoteEditorScreen
import com.tpeditz.privatevault.v2.ui.screens.NotesScreen
import com.tpeditz.privatevault.v2.ota.OtaState
import com.tpeditz.privatevault.v2.ota.pendingManifest
import com.tpeditz.privatevault.v2.ui.screens.OtaUpdatesScreen
import com.tpeditz.privatevault.v2.ui.screens.PasswordEditorScreen
import com.tpeditz.privatevault.v2.ui.screens.PasswordsScreen
import com.tpeditz.privatevault.v2.ui.screens.PrivacyDashboardScreen
import com.tpeditz.privatevault.v2.ui.screens.SecuritySettingsScreen
import com.tpeditz.privatevault.v2.ui.screens.SettingsScreen
import com.tpeditz.privatevault.v2.ui.screens.SetupVaultScreen
import com.tpeditz.privatevault.v2.ui.screens.ToolsScreen
import com.tpeditz.privatevault.v2.ui.screens.UnlockVaultScreen
import com.tpeditz.privatevault.v2.ui.theme.PrivateVaultTheme
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : FragmentActivity() {

    private val viewModel: VaultViewModel by viewModels {
        VaultViewModel.Factory(applicationContext)
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                viewModel.onScreenTurnedOff()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Enforce FLAG_SECURE by default before window renders
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Handle Share-In intent only on initial launch (configuration rotation must not replay consumed shares)
        if (savedInstanceState == null) {
            handleIncomingSendIntent(intent)
        }

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val lifecycleOwner = LocalLifecycleOwner.current
            val otaState by viewModel.otaState.collectAsStateWithLifecycle()
            val showPendingUpdateReminder by viewModel.showPendingUpdateReminder.collectAsStateWithLifecycle()
            val unknownSourcesLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) {
                // Result codes are not reliable for this Settings screen. Re-read the permission.
                viewModel.refreshOtaOnForeground()
            }

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_STOP -> {
                            if (!this@MainActivity.isChangingConfigurations) {
                                viewModel.onAppBackgrounded()
                            }
                        }
                        Lifecycle.Event.ON_START -> viewModel.onAppForegrounded()
                        Lifecycle.Event.ON_RESUME -> {
                            viewModel.refreshSystemSecurityStatus()
                            viewModel.refreshOtaOnForeground()
                        }
                        else -> {}
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            // Show clipboard countdown in toast or snackbar
            LaunchedEffect(uiState.clipboardCountdownSeconds) {
                val sec = uiState.clipboardCountdownSeconds
                if (sec != null && sec > 0 && sec % 10 == 0) {
                    Toast.makeText(this@MainActivity, "Clipboard will clear in ${sec}s", Toast.LENGTH_SHORT).show()
                }
            }

            // Dynamically synchronize FLAG_SECURE with screenshot protection and lock state
            LaunchedEffect(uiState.screenshotProtectionEnabled, uiState.isUnlocked) {
                if (!uiState.isUnlocked || uiState.screenshotProtectionEnabled) {
                    window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            // SAF Launchers & Dialog State
            var pendingBackupScope by remember { mutableStateOf<BackupExportScope?>(null) }
            var pendingBackupPassword by remember { mutableStateOf<CharArray?>(null) }
            var pendingRestorePassword by remember { mutableStateOf<CharArray?>(null) }
            var lastRestoreBackupUri by remember { mutableStateOf<Uri?>(null) }
            var lastRestoreCloudFile by remember { mutableStateOf<File?>(null) }

            var showFirstLaunchRestoreDialog by remember { mutableStateOf(false) }
            var firstLaunchRestorePassword by remember { mutableStateOf("") }
            var showRetryRestorePasswordDialog by remember { mutableStateOf(false) }
            var retryRestorePassword by remember { mutableStateOf("") }
            var showCloudBackupPasswordDialog by remember { mutableStateOf(false) }
            var cloudBackupPassword by remember { mutableStateOf("") }
            var confirmCloudBackupPassword by remember { mutableStateOf("") }
            var showCloudRestorePasswordDialog by remember { mutableStateOf(false) }
            var cloudRestorePassword by remember { mutableStateOf("") }
            var pendingDownloadSnapFileId by remember { mutableStateOf<String?>(null) }
            var pendingConnectedEmailForConsent by remember { mutableStateOf("") }

            LaunchedEffect(uiState.isUnlocked, uiState.isVaultInitialized, uiState.activeSlotId) {
                if (!uiState.isUnlocked && uiState.isVaultInitialized) {
                    showCloudBackupPasswordDialog = false
                    showCloudRestorePasswordDialog = false
                    showRetryRestorePasswordDialog = false
                    showFirstLaunchRestoreDialog = false
                    cloudBackupPassword = ""
                    confirmCloudBackupPassword = ""
                    cloudRestorePassword = ""
                    retryRestorePassword = ""
                    firstLaunchRestorePassword = ""
                    pendingBackupPassword?.fill('\u0000')
                    pendingRestorePassword?.fill('\u0000')
                    pendingBackupPassword = null
                    pendingRestorePassword = null
                    pendingBackupScope = null
                    pendingDownloadSnapFileId = null
                    pendingConnectedEmailForConsent = ""
                }
            }

            fun inspectLocalUriWithPassword(uri: Uri, passwordChars: CharArray) {
                val ins = runCatching { contentResolver.openInputStream(uri) }.getOrNull()
                if (ins != null) {
                    viewModel.inspectBackupForRestore(ins, passwordChars) { _, _ ->
                        java.util.Arrays.fill(passwordChars, '\u0000')
                    }
                } else {
                    java.util.Arrays.fill(passwordChars, '\u0000')
                    scope.launch {
                        snackbarHostState.showSnackbar("Private Vault couldn't open that file. Choose the backup again.")
                    }
                }
            }

            fun inspectCloudFileWithPassword(file: File, passwordChars: CharArray) {
                try {
                    val ins = FileInputStream(file)
                    viewModel.inspectBackupForRestore(ins, passwordChars) { payload, _ ->
                        java.util.Arrays.fill(passwordChars, '\u0000')
                        runCatching { ins.close() }
                        if (payload != null) {
                            runCatching { file.delete() }
                            if (lastRestoreCloudFile == file) {
                                lastRestoreCloudFile = null
                            }
                            viewModel.navigateToSecondary(SecondaryDestination.BackupAndRestore)
                        }
                    }
                } catch (_: Exception) {
                    java.util.Arrays.fill(passwordChars, '\u0000')
                    scope.launch {
                        snackbarHostState.showSnackbar("Private Vault couldn't open the downloaded backup.")
                    }
                }
            }

            val createBackupLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument("application/octet-stream")
            ) { uri: Uri? ->
                val activeScope = pendingBackupScope
                val activePwd = pendingBackupPassword
                pendingBackupScope = null
                pendingBackupPassword = null
                if (uri != null && activeScope != null && activePwd != null) {
                    val os = runCatching { contentResolver.openOutputStream(uri) }.getOrNull()
                    if (os != null) {
                        viewModel.exportStreamingBackup(
                            scope = activeScope,
                            passwordChars = activePwd,
                            outputStream = os,
                            onProgress = { _, _ -> },
                            onCleanupIncomplete = {
                                DocumentsContract.deleteDocument(contentResolver, uri)
                            },
                            onComplete = { success, err ->
                                java.util.Arrays.fill(activePwd, '\u0000')
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (success) "Backup saved successfully."
                                        else err ?: "Backup could not be completed. Your previous backup has been kept."
                                    )
                                }
                            }
                        )
                    } else {
                        java.util.Arrays.fill(activePwd, '\u0000')
                        scope.launch {
                            snackbarHostState.showSnackbar("Private Vault couldn't write to the chosen file.")
                        }
                    }
                } else if (activePwd != null) {
                    java.util.Arrays.fill(activePwd, '\u0000')
                }
            }

            val openBackupLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                val activePwd = pendingRestorePassword
                pendingRestorePassword = null
                if (uri != null && activePwd != null) {
                    lastRestoreCloudFile?.let { runCatching { it.delete() } }
                    lastRestoreCloudFile = null
                    lastRestoreBackupUri = uri
                    inspectLocalUriWithPassword(uri, activePwd)
                } else if (activePwd != null) {
                    java.util.Arrays.fill(activePwd, '\u0000')
                }
            }

            val pickCsvLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    val ins = runCatching { contentResolver.openInputStream(uri) }.getOrNull()
                    if (ins != null) {
                        viewModel.importCsv(ins) { imported, skipped, err ->
                            scope.launch {
                                val msg = err ?: "Imported $imported credentials ($skipped skipped)"
                                snackbarHostState.showSnackbar(msg)
                            }
                        }
                    } else {
                        scope.launch {
                            snackbarHostState.showSnackbar("Unable to open the selected CSV file.")
                        }
                    }
                }
            }

            val pickVisualMediaLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.PickMultipleVisualMedia()
            ) { uris: List<Uri> ->
                if (uris.isNotEmpty()) {
                    viewModel.importVisualMedia(uris) { imported, failed ->
                        scope.launch {
                            val msg = "Imported $imported media item(s)" + if (failed > 0) " ($failed failed)" else ""
                            snackbarHostState.showSnackbar(msg)
                        }
                    }
                }
            }

            val pickDocumentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenMultipleDocuments()
            ) { uris: List<Uri> ->
                if (uris.isNotEmpty()) {
                    viewModel.importDocuments(uris) { imported, failed ->
                        scope.launch {
                            val msg = "Imported $imported document(s)" + if (failed > 0) " ($failed failed)" else ""
                            snackbarHostState.showSnackbar(msg)
                        }
                    }
                }
            }

            var pendingTreeExportScope by remember { mutableStateOf(SelectionScope.NONE) }
            var pendingTreeExportIds by remember { mutableStateOf<List<String>>(emptyList()) }
            var pendingTreeExportSessionId by remember { mutableStateOf<Long?>(null) }
            val exportTreeLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocumentTree()
            ) { treeUri: Uri? ->
                val targetScope = pendingTreeExportScope
                val targetIds = pendingTreeExportIds
                val targetSessionId = pendingTreeExportSessionId
                pendingTreeExportScope = SelectionScope.NONE
                pendingTreeExportIds = emptyList()
                pendingTreeExportSessionId = null
                if (treeUri != null && targetIds.isNotEmpty()) {
                    if (targetSessionId == null || viewModel.currentSessionId() != targetSessionId) {
                        scope.launch {
                            snackbarHostState.showSnackbar("Vault session changed. Export cancelled.")
                        }
                        return@rememberLauncherForActivityResult
                    }
                    val state = viewModel.uiState.value
                    val mediaToExport = if (targetScope == SelectionScope.PHOTOS_VIDEOS) {
                        state.media.filter { targetIds.contains(it.id) }
                    } else emptyList()
                    val docsToExport = if (targetScope == SelectionScope.DOCUMENTS) {
                        state.documents.filter { targetIds.contains(it.id) }
                    } else emptyList()
                    viewModel.exportItemsToTree(treeUri, mediaToExport, docsToExport) { saved, failed, cancelled ->
                        scope.launch {
                            val msg = when {
                                cancelled -> "Export cancelled. $saved file(s) saved."
                                failed == 0 -> "Exported $saved file(s) to Files."
                                else -> "Exported $saved file(s) ($failed failed)."
                            }
                            snackbarHostState.showSnackbar(msg)
                        }
                    }
                }
            }

            val driveConsentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartIntentSenderForResult()
            ) { result ->
                val resolvedEmail = pendingConnectedEmailForConsent.ifBlank { uiState.connectedGoogleEmail }
                when (val authState = GoogleDriveAuthHelper.parseAuthorizationConsentResult(this@MainActivity, result.data, resolvedEmail)) {
                    is GoogleDriveAuthHelper.DriveAuthState.Authorized -> {
                        scope.launch {
                            snackbarHostState.showSnackbar("Google Drive access connected")
                        }
                    }
                    is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                        scope.launch {
                            snackbarHostState.showSnackbar(authState.userMessage)
                        }
                    }
                    is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> Unit
                }
            }

            PrivateVaultTheme(themePreference = uiState.themePreference) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Scaffold(
                        snackbarHost = { SnackbarHost(snackbarHostState) },
                        bottomBar = {
                            if (uiState.isUnlocked && uiState.currentSecondary is SecondaryDestination.None) {
                                val scheme = MaterialTheme.colorScheme
                                NavigationBar(containerColor = scheme.surface, tonalElevation = 0.dp) {
                                    PrimaryTab.values().forEach { tab ->
                                        val active = uiState.currentTab == tab
                                        val icon = when (tab) {
                                            PrimaryTab.HOME -> if (active) Icons.Rounded.Home else Icons.Outlined.Home
                                            PrimaryTab.NOTES -> if (active) Icons.Rounded.Description else Icons.Outlined.Description
                                            PrimaryTab.PASSWORDS -> if (active) Icons.Rounded.Key else Icons.Outlined.Key
                                            PrimaryTab.MEDIA -> if (active) Icons.Rounded.PhotoLibrary else Icons.Outlined.PhotoLibrary
                                            PrimaryTab.SETTINGS -> if (active) Icons.Rounded.Settings else Icons.Outlined.Settings
                                        }
                                        NavigationBarItem(
                                            selected = active,
                                            colors = NavigationBarItemDefaults.colors(
                                                indicatorColor = scheme.primaryContainer,
                                                selectedIconColor = scheme.onPrimaryContainer,
                                                selectedTextColor = scheme.primary,
                                                unselectedIconColor = scheme.onSurfaceVariant,
                                                unselectedTextColor = scheme.onSurfaceVariant
                                            ),
                                            onClick = { viewModel.navigateToTab(tab) },
                                            icon = { Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp)) },
                                            label = {
                                                Text(
                                                    text = tab.label,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    ) { innerPadding ->
                        LaunchedEffect(uiState.activeSnackbarMessage, uiState.activeErrorMessage) {
                            val msg = uiState.activeErrorMessage ?: uiState.activeSnackbarMessage
                            if (!msg.isNullOrBlank()) {
                                viewModel.clearActiveFeedbackMessages()
                                snackbarHostState.showSnackbar(msg)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .consumeWindowInsets(innerPadding)
                        ) {
                            if (!uiState.isVaultInitialized) {
                                SetupVaultScreen(
                                    isLoading = uiState.isLoading,
                                    pendingRestorePayload = uiState.pendingRestorePayload,
                                    onCreateVault = { chars, cb -> viewModel.createVault(chars, cb) },
                                    onCreateVaultWithRestore = { chars, cb ->
                                        viewModel.createVaultAndCommitRestore(chars, onComplete = cb)
                                    },
                                    onRestoreBackupClicked = {
                                        firstLaunchRestorePassword = ""
                                        showFirstLaunchRestoreDialog = true
                                    },
                                    onCancelRestore = {
                                        viewModel.clearPendingRestore()
                                    }
                                )
                            } else if (!uiState.isUnlocked) {
                                UnlockVaultScreen(
                                    isLoading = uiState.isLoading,
                                    isBiometricAvailable = BiometricKeystoreManager.canAuthenticate(this@MainActivity) &&
                                        BiometricKeystoreManager.hasKeystoreKey(),
                                    lockoutRemainingSeconds = uiState.lockoutRemainingSeconds,
                                    onUnlockWithPassword = { chars, cb -> viewModel.unlockWithPassword(chars, cb) },
                                    onUnlockWithBiometric = {
                                        if (uiState.lockoutRemainingSeconds > 0) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar("Too many failed attempts. Try again in ${uiState.lockoutRemainingSeconds}s.")
                                            }
                                            return@UnlockVaultScreen
                                        }
                                        val authGeneration = viewModel.captureUnlockRequestGeneration()
                                        scope.launch {
                                            val unlockInfo = viewModel.getBiometricUnlockInfo()
                                            if (unlockInfo != null) {
                                                val (iv, alias) = unlockInfo
                                                val cipher = BiometricKeystoreManager.getDecryptCipherForUnlock(iv, alias)
                                                if (cipher != null) {
                                                    val prompt = BiometricPrompt(
                                                        this@MainActivity,
                                                        ContextCompat.getMainExecutor(this@MainActivity),
                                                        object : BiometricPrompt.AuthenticationCallback() {
                                                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                                                val authCipher = result.cryptoObject?.cipher
                                                                if (authCipher == null) {
                                                                    scope.launch {
                                                                        snackbarHostState.showSnackbar("Biometric verification failed. Please use your password.")
                                                                    }
                                                                    return
                                                                }
                                                                viewModel.unlockWithBiometric(authCipher, authGeneration) { success, err ->
                                                                    if (!success) {
                                                                        scope.launch { snackbarHostState.showSnackbar(err ?: "Biometric authentication failed. Please use your password.") }
                                                                    }
                                                                }
                                                            }
                                                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                                                val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                                                    errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                                                    errorCode == BiometricPrompt.ERROR_CANCELED
                                                                if (!cancelled) {
                                                                    scope.launch { snackbarHostState.showSnackbar("Biometric authentication failed. Please use your password.") }
                                                                }
                                                            }
                                                        }
                                                    )
                                                    val promptInfo = BiometricPrompt.PromptInfo.Builder()
                                                        .setTitle("Unlock Private Vault")
                                                        .setSubtitle("Confirm your biometric identity")
                                                        .setNegativeButtonText("Use Password")
                                                        .build()
                                                    prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
                                                } else {
                                                    snackbarHostState.showSnackbar("Biometric unlock needs to be set up again in Settings.")
                                                }
                                            } else {
                                                snackbarHostState.showSnackbar("Biometric unlock is not set up.")
                                            }
                                        }
                                    }
                                )
                            } else {
                                // Vault is Unlocked: Handle Screen Routing
                                BackHandler(
                                    enabled = uiState.selectionScope != SelectionScope.NONE ||
                                        (uiState.currentSecondary !is SecondaryDestination.None &&
                                            uiState.currentSecondary !is SecondaryDestination.NoteEditor)
                                ) {
                                    viewModel.navigateBack()
                                }

                                when (val sec = uiState.currentSecondary) {
                                    is SecondaryDestination.NoteEditor -> {
                                        val editorDest = sec
                                        val draft = viewModel.currentEditor(sec) as? com.tpeditz.privatevault.v2.ui.NoteDraft
                                        if (draft != null) androidx.compose.runtime.CompositionLocalProvider(
                                            androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null
                                        ) {
                                            NoteEditorScreen(
                                                retained = draft,
                                                noteId = editorDest.noteId,
                                                uiState = uiState,
                                                onSaveNote = { record, onComplete ->
                                                    viewModel.saveNote(record) { success, errorMsg ->
                                                        val stillUnlockedHere = viewModel.uiState.value.isUnlocked &&
                                                            viewModel.uiState.value.currentSecondary == editorDest
                                                        onComplete(success && stillUnlockedHere, errorMsg)
                                                        if (success && stillUnlockedHere) {
                                                            scope.launch {
                                                                snackbarHostState.showSnackbar("Note saved successfully")
                                                            }
                                                        }
                                                    }
                                                },
                                                onDeleteNote = { viewModel.deleteNote(it) },
                                                onBack = {
                                                    if (viewModel.uiState.value.isUnlocked &&
                                                        viewModel.uiState.value.currentSecondary == editorDest
                                                    ) {
                                                        viewModel.navigateBack()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                    is SecondaryDestination.PasswordEditor -> {
                                        val draft = viewModel.currentEditor(sec) as? com.tpeditz.privatevault.v2.ui.LoginDraft
                                        if (draft != null) androidx.compose.runtime.CompositionLocalProvider(
                                            androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null
                                        ) {
                                            PasswordEditorScreen(
                                                retained = draft,
                                                credentialId = sec.credentialId,
                                                uiState = uiState,
                                                onSaveCredential = { record, done -> viewModel.saveEditorItem(record, done) },
                                                onDeleteCredential = { viewModel.deleteCredential(it) },
                                                onRestorePassword = { cid, hist -> viewModel.restorePreviousPassword(cid, hist) },
                                                onCopyPassword = { l, p -> viewModel.copySensitivePassword(l, p) },
                                                onBack = { viewModel.navigateBack() }
                                            )
                                        }
                                    }
                                    is SecondaryDestination.MediaViewer -> {
                                        MediaViewerScreen(
                                            mediaId = sec.mediaId,
                                            viewModel = viewModel,
                                            mediaList = uiState.media,
                                            onDeleteMedia = { viewModel.deleteMedia(it) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.DocumentViewer -> {
                                        DocumentViewerScreen(
                                            documentId = sec.documentId,
                                            viewModel = viewModel,
                                            documentsList = uiState.documents,
                                            onDeleteDocument = { viewModel.deleteDocument(it) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.LinkEditor -> {
                                        val draft = viewModel.currentEditor(sec) as? com.tpeditz.privatevault.v2.ui.LinkDraft
                                        if (draft != null) androidx.compose.runtime.CompositionLocalProvider(
                                            androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null
                                        ) {
                                            LinkEditorScreen(
                                                retained = draft,
                                                linkId = sec.linkId,
                                                uiState = uiState,
                                                onSaveLink = { record, done -> viewModel.saveEditorItem(record, done) },
                                                onBack = { viewModel.navigateBack() }
                                            )
                                        }
                                    }
                                    is SecondaryDestination.PrivacyDashboard -> {
                                        PrivacyDashboardScreen(
                                            uiState = uiState,
                                            onNavigateToTab = { viewModel.navigateToTab(it) },
                                            onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.Tools, is SecondaryDestination.ToolsStrengthAudit -> {
                                        ToolsScreen(
                                            uiState = uiState,
                                            initialTab = if (sec is SecondaryDestination.ToolsStrengthAudit) 1 else 0,
                                            onCopyPassword = { l, p -> viewModel.copySensitivePassword(l, p) },
                                            onSaveAuthenticator = { viewModel.saveAuthenticator(it) },
                                            onDeleteAuthenticator = { viewModel.deleteAuthenticator(it) },
                                            onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.Authenticator -> {
                                        ToolsScreen(
                                            uiState = uiState,
                                            initialTab = 2,
                                            onCopyPassword = { l, p -> viewModel.copySensitivePassword(l, p) },
                                            onSaveAuthenticator = { viewModel.saveAuthenticator(it) },
                                            onDeleteAuthenticator = { viewModel.deleteAuthenticator(it) },
                                            onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.BackupAndRestore -> {
                                        BackupRestoreScreen(
                                            uiState = uiState,
                                            onTriggerCreateBackupDocument = { scopeVal, pwd ->
                                                pendingBackupScope = scopeVal
                                                pendingBackupPassword = pwd
                                                val df = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                                viewModel.grantFilePickerImmunity()
                                                createBackupLauncher.launch("private_vault_backup_$df.pvault")
                                            },
                                            onTriggerOpenBackupDocument = { pwd ->
                                                pendingRestorePassword = pwd
                                                viewModel.grantFilePickerImmunity()
                                                openBackupLauncher.launch(arrayOf("*/*"))
                                            },
                                            onConfirmRestore = { mode ->
                                                viewModel.confirmRestore(mode) { success ->
                                                    scope.launch {
                                                        val errMsg = viewModel.uiState.value.pendingRestoreError?.message
                                                        snackbarHostState.showSnackbar(
                                                            when {
                                                                success -> "Vault restored successfully."
                                                                errMsg != null -> errMsg
                                                                else -> "Restore cancelled."
                                                            }
                                                        )
                                                    }
                                                }
                                            },
                                            onCancelOperation = {
                                                viewModel.cancelBackup()
                                                viewModel.cancelRestore()
                                            },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.CloudBackup -> {
                                        val consentCallback: (android.app.PendingIntent) -> Unit = { pi ->
                                            viewModel.grantFilePickerImmunity()
                                            pendingConnectedEmailForConsent = uiState.connectedGoogleEmail
                                            driveConsentLauncher.launch(IntentSenderRequest.Builder(pi).build())
                                        }
                                        CloudBackupScreen(
                                            uiState = uiState,
                                            isDriveConfigured = GoogleDriveAuthHelper.isGoogleDriveConfigured(),
                                            onConnectGoogle = {
                                                if (uiState.activeSlotId != 0 || !uiState.isUnlocked) {
                                                    scope.launch { snackbarHostState.showSnackbar("Unlock your main vault first.") }
                                                } else if (!GoogleDriveAuthHelper.isPlayServicesAvailable(this@MainActivity)) {
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar("Google Play Services is unavailable on this device.")
                                                    }
                                                } else {
                                                    viewModel.grantFilePickerImmunity()
                                                    scope.launch {
                                                        val signInRes = GoogleDriveAuthHelper.signInWithCredentialManager(this@MainActivity)
                                                        signInRes.onSuccess { email ->
                                                            pendingConnectedEmailForConsent = email
                                                            viewModel.onGoogleAccountConnected(email)
                                                            viewModel.authorizeGoogleDrive(email) { authState ->
                                                                when (authState) {
                                                                    is GoogleDriveAuthHelper.DriveAuthState.Authorized -> {
                                                                        scope.launch {
                                                                            snackbarHostState.showSnackbar("Connected Google account: $email")
                                                                        }
                                                                    }
                                                                    is GoogleDriveAuthHelper.DriveAuthState.NeedsConsent -> {
                                                                        viewModel.grantFilePickerImmunity()
                                                                        driveConsentLauncher.launch(IntentSenderRequest.Builder(authState.pendingIntent).build())
                                                                    }
                                                                    is GoogleDriveAuthHelper.DriveAuthState.Failed -> {
                                                                        scope.launch {
                                                                            snackbarHostState.showSnackbar(authState.userMessage)
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }.onFailure { err ->
                                                            scope.launch {
                                                                snackbarHostState.showSnackbar(
                                                                    com.tpeditz.privatevault.v2.ui.VaultErrorMapper.mapGoogleSignInError(err)
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            onDisconnectGoogle = {
                                                viewModel.disconnectGoogleAccount { ok, err ->
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            if (ok) "Disconnected Google Drive"
                                                            else err ?: "Could not disconnect Google Drive"
                                                        )
                                                    }
                                                }
                                            },
                                            onUploadCloudBackup = { pwdChars ->
                                                if (pwdChars != null && pwdChars.isNotEmpty()) {
                                                    viewModel.uploadCloudBackup(
                                                        backupPasswordChars = pwdChars,
                                                        onConsentRequired = consentCallback
                                                    ) { success, err ->
                                                        scope.launch {
                                                            snackbarHostState.showSnackbar(
                                                                if (success) "Cloud backup uploaded successfully"
                                                                else err ?: "Could not upload cloud backup."
                                                            )
                                                        }
                                                    }
                                                } else {
                                                    cloudBackupPassword = ""
                                                    confirmCloudBackupPassword = ""
                                                    showCloudBackupPasswordDialog = true
                                                }
                                            },
                                            onConfigureAutoBackup = { enabled, recoveryPwd ->
                                                viewModel.configureAutomaticCloudBackup(
                                                    enabled = enabled,
                                                    recoveryPasswordChars = recoveryPwd,
                                                    onConsentRequired = consentCallback
                                                ) { ok, err ->
                                                    scope.launch {
                                                        val msg = when {
                                                            ok && enabled -> "Automatic backup enabled"
                                                            ok && !enabled -> "Automatic backup turned off"
                                                            else -> err ?: "Could not update automatic backup"
                                                        }
                                                        snackbarHostState.showSnackbar(msg)
                                                    }
                                                }
                                            },
                                            onSetCloudFrequency = { viewModel.setCloudBackupFrequency(it) },
                                            onSetCloudWifiOnly = { viewModel.setCloudBackupWifiOnly(it) },
                                            onQuerySnapshots = { callback ->
                                                viewModel.queryCloudSnapshots(onConsentRequired = consentCallback) { list, err ->
                                                    callback(list, err)
                                                }
                                            },
                                            onDownloadSnapshot = { snapFileId ->
                                                pendingDownloadSnapFileId = snapFileId
                                                cloudRestorePassword = ""
                                                showCloudRestorePasswordDialog = true
                                            },
                                            onDeleteSnapshot = { snapFileId, onDeleted ->
                                                viewModel.deleteCloudSnapshot(snapFileId) { success ->
                                                    onDeleted(success)
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(if (success) "Backup deleted" else "Could not delete backup")
                                                    }
                                                }
                                            },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.SecuritySettings -> {
                                        SecuritySettingsScreen(
                                            uiState = uiState,
                                            onSetScreenshotProtection = { viewModel.setScreenshotProtection(it) },
                                            onSetLockOnScreenOff = { viewModel.setLockOnScreenOff(it) },
                                            onSetAutoLockTimeout = { viewModel.setAutoLockTimeout(it) },
                                            onSetClipboardTtl = { viewModel.setClipboardTtl(it) },
                                            onEnableBiometrics = {
                                                scope.launch {
                                                    if (!BiometricKeystoreManager.canAuthenticate(this@MainActivity)) {
                                                        snackbarHostState.showSnackbar("Biometric unlock is not available or no biometrics are enrolled on this device.")
                                                        return@launch
                                                    }
                                                    val staged = if (viewModel.canEnrollBiometrics()) {
                                                        BiometricKeystoreManager.getEncryptCipherForStagedEnrollment(
                                                            viewModel.getActiveBiometricAlias()
                                                        )
                                                    } else null
                                                    if (staged != null) {
                                                        val prompt = BiometricPrompt(
                                                            this@MainActivity,
                                                            ContextCompat.getMainExecutor(this@MainActivity),
                                                            object : BiometricPrompt.AuthenticationCallback() {
                                                                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                                                    val authCipher = result.cryptoObject?.cipher
                                                                    if (authCipher == null) {
                                                                        BiometricKeystoreManager.discardStagedAlias(staged.targetAlias)
                                                                        scope.launch {
                                                                            snackbarHostState.showSnackbar("Biometric setup could not be verified. Previous settings unchanged.")
                                                                        }
                                                                        return
                                                                    }
                                                                    scope.launch {
                                                                        val ok = viewModel.enrollBiometrics(authCipher, staged.targetAlias)
                                                                        snackbarHostState.showSnackbar(if (ok) "Biometric quick-unlock enabled" else "Could not save biometric unlock. Please try again.")
                                                                    }
                                                                }
                                                                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                                                    BiometricKeystoreManager.discardStagedAlias(staged.targetAlias)
                                                                    val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                                                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                                                        errorCode == BiometricPrompt.ERROR_CANCELED
                                                                    val msg = if (cancelled) {
                                                                        "Biometric setup cancelled. Previous settings unchanged."
                                                                    } else {
                                                                        "Biometric setup failed. Please try again or use your password."
                                                                    }
                                                                    scope.launch { snackbarHostState.showSnackbar(msg) }
                                                                }
                                                            }
                                                        )
                                                        val promptInfo = BiometricPrompt.PromptInfo.Builder()
                                                            .setTitle("Enable Biometric Unlock")
                                                            .setSubtitle("Confirm your biometric identity to unlock your vault")
                                                            .setNegativeButtonText("Cancel")
                                                            .build()
                                                        prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(staged.cipher))
                                                    } else {
                                                        snackbarHostState.showSnackbar("Biometric unlock is unavailable for this vault.")
                                                    }
                                                }
                                            },
                                            onDisableBiometrics = { viewModel.disableBiometrics() },
                                            onProvisionDecoy = { primaryPwd, decoyPwd ->
                                                viewModel.provisionDecoy(primaryPwd, decoyPwd) { ok, err ->
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            if (ok) "Decoy vault created successfully"
                                                            else "Failed to create decoy: ${err ?: "Please try again."}"
                                                        )
                                                    }
                                                }
                                            },
                                            onDisableDecoy = { primaryPwd ->
                                                viewModel.disableDecoyWithResult(primaryPwd) { ok, err ->
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            if (ok) "Decoy vault disabled"
                                                            else err ?: "Failed to disable decoy: incorrect primary password"
                                                        )
                                                    }
                                                }
                                            },
                                            onChangeMasterPassword = { currentPwd, newPwd, cb ->
                                                viewModel.changeMasterPassword(currentPwd, newPwd, cb)
                                            },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.OtaUpdates -> {
                                        OtaUpdatesScreen(
                                            otaUpdateManager = viewModel.otaUpdateManager,
                                            onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                                            onDownloadUpdate = { viewModel.startUpdateDownload(it) },
                                            automaticCheckEnabled = uiState.automaticOtaCheckEnabled,
                                            onSetAutomaticCheck = { viewModel.setAutomaticOtaCheckEnabled(it) },
                                            betaChannelOptIn = uiState.betaChannelOptIn,
                                            betaEnrollmentAllowed = uiState.betaEnrollmentAllowed,
                                            onlineMaintenanceActive = uiState.onlineMaintenanceActive,
                                            otaCheckIntervalHours = uiState.otaCheckIntervalHours,
                                            onSetBetaChannelOptIn = { viewModel.setBetaChannelOptIn(it) },
                                            onInstallNow = { viewModel.launchPackageInstaller(it) },
                                            onCancelDownload = { viewModel.cancelUpdateDownload() },
                                            onOpenUnknownSources = {
                                                viewModel.rearmPendingUpdateReminder()
                                                val settingsIntent = viewModel.otaUpdateManager.unknownSourcesSettingsIntent()
                                                if (settingsIntent != null) {
                                                    runCatching { unknownSourcesLauncher.launch(settingsIntent) }.onFailure {
                                                        scope.launch { snackbarHostState.showSnackbar("Open Android settings to allow app updates, then return here.") }
                                                    }
                                                } else {
                                                    viewModel.refreshOtaOnForeground()
                                                }
                                            },
                                            onRefreshPermission = { viewModel.refreshOtaOnForeground() },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.Feedback -> {
                                        FeedbackScreen(
                                            feedbackState = uiState.feedbackState,
                                            betaChannelOptIn = uiState.betaChannelOptIn,
                                            betaEnrollmentAllowed = uiState.betaEnrollmentAllowed,
                                            isSubmittingFeedback = uiState.isSubmittingFeedback,
                                            feedbackSubmissionResult = uiState.feedbackSubmissionResult,
                                            onConsumeFeedbackSubmissionResult = { viewModel.clearFeedbackSubmissionResult() },
                                            onBack = { viewModel.navigateBack() },
                                            onSubmitFeedback = { cat, msg, contact, consent, cb ->
                                                viewModel.submitFeedback(cat, msg, contact, consent, cb)
                                            },
                                            onSubmitDisabledNotice = { msg -> viewModel.notifyFeedbackStatus(msg) }
                                        )
                                    }
                                    is SecondaryDestination.About -> {
                                        AboutScreen(
                                            onCopyText = { l, t -> viewModel.copyPublicText(l, t) },
                                            onBack = { viewModel.navigateBack() }
                                        )
                                    }
                                    is SecondaryDestination.None -> {
                                        when (uiState.currentTab) {
                                            PrimaryTab.HOME -> HomeScreen(
                                                uiState = uiState,
                                                onNavigateToTab = { viewModel.navigateToTab(it) },
                                                onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                                onLockVault = { viewModel.lockVault() },
                                                onDismissAnnouncement = { viewModel.dismissAnnouncement(it) }
                                            )
                                            PrimaryTab.NOTES -> NotesScreen(
                                                uiState = uiState,
                                                onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                                onSaveNote = { viewModel.saveNote(it) },
                                                onDeleteNote = { id, p -> viewModel.deleteNote(id, p) },
                                                onRestoreNote = { viewModel.restoreSelected(SelectionScope.NOTES, setOf(it)) },
                                                onRestoreSelected = { viewModel.restoreSelected(SelectionScope.NOTES, it) },
                                                onToggleChecklist = { nid, eid -> viewModel.toggleChecklistItem(nid, eid) },
                                                onSearchChange = { viewModel.setSearchQuery(it) },
                                                onEnterSelectionMode = { s, id -> viewModel.enterSelectionMode(s, id) },
                                                onToggleSelection = { s, id -> viewModel.toggleSelection(s, id) },
                                                onSelectAll = { s, ids -> viewModel.selectAllInScope(s, ids) },
                                                onNarrowSelection = { s, visible -> viewModel.narrowSelectionToVisible(s, visible) },
                                                onClearSelection = { viewModel.clearSelection() },
                                                onDeleteSelected = { s, ids, perm ->
                                                    viewModel.deleteSelectedItems(s, ids, perm) { _, _, summary ->
                                                        scope.launch { snackbarHostState.showSnackbar(summary) }
                                                    }
                                                },
                                                onCancelBulkOperation = { viewModel.cancelBulkOperation() }
                                            )
                                            PrimaryTab.PASSWORDS -> PasswordsScreen(
                                                uiState = uiState,
                                                onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                                onSaveCredential = { viewModel.saveCredential(it) },
                                                onDeleteCredential = { id, p -> viewModel.deleteCredential(id, p) },
                                                onRestoreCredential = { viewModel.restoreSelected(SelectionScope.PASSWORDS, setOf(it)) },
                                                onRestoreSelected = { viewModel.restoreSelected(SelectionScope.PASSWORDS, it) },
                                                onCopyPassword = { l, p -> viewModel.copySensitivePassword(l, p) },
                                                onSearchChange = { viewModel.setSearchQuery(it) },
                                                onPickCsvFile = { viewModel.grantFilePickerImmunity(); pickCsvLauncher.launch(arrayOf("*/*")) },
                                                onEnterSelectionMode = { s, id -> viewModel.enterSelectionMode(s, id) },
                                                onToggleSelection = { s, id -> viewModel.toggleSelection(s, id) },
                                                onSelectAll = { s, ids -> viewModel.selectAllInScope(s, ids) },
                                                onNarrowSelection = { s, visible -> viewModel.narrowSelectionToVisible(s, visible) },
                                                onClearSelection = { viewModel.clearSelection() },
                                                onDeleteSelected = { s, ids, perm ->
                                                    viewModel.deleteSelectedItems(s, ids, perm) { _, _, summary ->
                                                        scope.launch { snackbarHostState.showSnackbar(summary) }
                                                    }
                                                },
                                                onCancelBulkOperation = { viewModel.cancelBulkOperation() }
                                            )
                                            PrimaryTab.MEDIA -> MediaScreen(
                                                uiState = uiState,
                                                onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                                onPickMedia = {
                                                    viewModel.grantFilePickerImmunity()
                                                    pickVisualMediaLauncher.launch(
                                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                                    )
                                                },
                                                onPickDocument = {
                                                    viewModel.grantFilePickerImmunity()
                                                    pickDocumentLauncher.launch(arrayOf("*/*"))
                                                },
                                                onDeleteMedia = { viewModel.deleteMedia(it) },
                                                onDeleteDocument = { viewModel.deleteDocument(it) },
                                                onDeleteLink = { viewModel.deleteLink(it) },
                                                onMoveToAlbum = viewModel::moveToAlbum,
                                                onCreateAlbum = { viewModel.createAlbum(it) },
                                                onDeleteAlbum = { viewModel.deleteAlbum(it) },
                                                onLoadThumbnail = { media -> viewModel.loadDecryptedThumbnailBytes(media) },
                                                onEnterSelectionMode = { s, id -> viewModel.enterSelectionMode(s, id) },
                                                onToggleSelection = { s, id -> viewModel.toggleSelection(s, id) },
                                                onSelectAll = { s, ids -> viewModel.selectAllInScope(s, ids) },
                                                onClearSelection = { viewModel.clearSelection() },
                                                onDeleteSelected = { s, ids, perm ->
                                                    viewModel.deleteSelectedItems(s, ids, perm) { _, _, summary ->
                                                        scope.launch { snackbarHostState.showSnackbar(summary) }
                                                    }
                                                },
                                                onSaveSelectedToGallery = { mediaList ->
                                                    viewModel.saveMediaListToGallery(mediaList) { saved, failed, cancelled ->
                                                        scope.launch {
                                                            val msg = when {
                                                                cancelled -> "Gallery save cancelled. $saved item(s) saved."
                                                                failed == 0 -> "Saved $saved item(s) to Gallery."
                                                                else -> "Saved $saved item(s) to Gallery ($failed failed)."
                                                            }
                                                            snackbarHostState.showSnackbar(msg)
                                                        }
                                                    }
                                                },
                                                onExportSelectedToFiles = { s, ids ->
                                                    val sid = viewModel.currentSessionId()
                                                    if (sid != null) {
                                                        pendingTreeExportScope = s
                                                        pendingTreeExportIds = ids
                                                        pendingTreeExportSessionId = sid
                                                        viewModel.grantFilePickerImmunity()
                                                        exportTreeLauncher.launch(null)
                                                    }
                                                },
                                                onCancelBulkOperation = { viewModel.cancelBulkOperation() }
                                            )
                                            PrimaryTab.SETTINGS -> SettingsScreen(
                                                uiState = uiState,
                                                onNavigateToSecondary = { viewModel.navigateToSecondary(it) },
                                                onSetTheme = { viewModel.setTheme(it) },
                                                onSetScreenshotProtection = { viewModel.setScreenshotProtection(it) },
                                                onSetAutoLockTimeout = { viewModel.setAutoLockTimeout(it) }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (showFirstLaunchRestoreDialog && !uiState.isVaultInitialized) {
                            var pwdError by remember { mutableStateOf<String?>(null) }
                            AlertDialog(
                                onDismissRequest = { showFirstLaunchRestoreDialog = false; firstLaunchRestorePassword = "" },
                                title = { Text("Restore Vault from Backup") },
                                text = {
                                    androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                                        Text("Enter the backup password used to encrypt the .pvault backup file:", style = MaterialTheme.typography.bodySmall)
                                        OutlinedTextField(
                                            value = firstLaunchRestorePassword,
                                            onValueChange = { firstLaunchRestorePassword = it; pwdError = null },
                                            label = { Text("Backup Password") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (pwdError != null) {
                                            Text(pwdError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            if (firstLaunchRestorePassword.isEmpty()) {
                                                pwdError = "Backup password cannot be empty"
                                            } else {
                                                pendingRestorePassword = firstLaunchRestorePassword.toCharArray()
                                                firstLaunchRestorePassword = ""
                                                showFirstLaunchRestoreDialog = false
                                                viewModel.grantFilePickerImmunity()
                                                openBackupLauncher.launch(arrayOf("*/*"))
                                            }
                                        }
                                    ) {
                                        Text("Select .pvault File")
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showFirstLaunchRestoreDialog = false; firstLaunchRestorePassword = "" }) {
                                        Text("Cancel")
                                    }
                                }
                            )
                        }

                        if (showCloudBackupPasswordDialog && uiState.isUnlocked && uiState.activeSlotId == 0) {
                            var cloudPwdError by remember { mutableStateOf<String?>(null) }
                            val strengthReport = remember(cloudBackupPassword) {
                                if (cloudBackupPassword.isNotEmpty()) OfflinePasswordStrengthEstimator.evaluate(cloudBackupPassword) else null
                            }
                            AlertDialog(
                                onDismissRequest = {
                                    cloudBackupPassword = ""
                                    confirmCloudBackupPassword = ""
                                    showCloudBackupPasswordDialog = false
                                },
                                title = { Text("Cloud Backup Password") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            "Set a strong password (at least ${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH} characters) to encrypt this cloud snapshot. You will need it to restore from Google Drive.",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        OutlinedTextField(
                                            value = cloudBackupPassword,
                                            onValueChange = { cloudBackupPassword = it; cloudPwdError = null },
                                            label = { Text("Cloud Backup Password (${PasswordPolicy.MIN_NEW_PASSWORD_LENGTH}+ chars)") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = confirmCloudBackupPassword,
                                            onValueChange = { confirmCloudBackupPassword = it; cloudPwdError = null },
                                            label = { Text("Confirm Cloud Backup Password") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (strengthReport != null) {
                                            Text(
                                                "Strength: ${strengthReport.band.label} (${strengthReport.estimatedEntropyBits} bits)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (cloudPwdError != null) {
                                            Text(cloudPwdError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            val validation = PasswordPolicy.validateNewPassword(
                                                cloudBackupPassword,
                                                confirmCloudBackupPassword,
                                                "Cloud backup password"
                                            )
                                            if (!validation.isValid) {
                                                cloudPwdError = validation.errorMessage
                                            } else {
                                                val pwdChars = cloudBackupPassword.toCharArray()
                                                cloudBackupPassword = ""
                                                confirmCloudBackupPassword = ""
                                                showCloudBackupPasswordDialog = false
                                                viewModel.uploadCloudBackup(
                                                    backupPasswordChars = pwdChars,
                                                    onConsentRequired = { pi ->
                                                        viewModel.grantFilePickerImmunity()
                                                        pendingConnectedEmailForConsent = uiState.connectedGoogleEmail
                                                        driveConsentLauncher.launch(IntentSenderRequest.Builder(pi).build())
                                                    }
                                                ) { success, err ->
                                                    java.util.Arrays.fill(pwdChars, '\u0000')
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            if (success) "Cloud backup uploaded successfully"
                                                            else err ?: "Could not upload cloud backup."
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Text("Back Up Now")
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = {
                                            cloudBackupPassword = ""
                                            confirmCloudBackupPassword = ""
                                            showCloudBackupPasswordDialog = false
                                        }
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            )
                        }

                        if (showCloudRestorePasswordDialog && uiState.isUnlocked && uiState.activeSlotId == 0) {
                            var restorePwdError by remember { mutableStateOf<String?>(null) }
                            AlertDialog(
                                onDismissRequest = {
                                    cloudRestorePassword = ""
                                    showCloudRestorePasswordDialog = false
                                },
                                title = { Text("Restore Cloud Snapshot") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text("Enter the password that was used to encrypt this cloud snapshot:", style = MaterialTheme.typography.bodySmall)
                                        OutlinedTextField(
                                            value = cloudRestorePassword,
                                            onValueChange = { cloudRestorePassword = it; restorePwdError = null },
                                            label = { Text("Snapshot Password") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (restorePwdError != null) {
                                            Text(restorePwdError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            if (cloudRestorePassword.isEmpty()) {
                                                restorePwdError = "Password cannot be empty"
                                            } else {
                                                val snapId = pendingDownloadSnapFileId ?: return@Button
                                                val pwd = cloudRestorePassword.toCharArray()
                                                cloudRestorePassword = ""
                                                showCloudRestorePasswordDialog = false
                                                scope.launch { snackbarHostState.showSnackbar("Downloading cloud snapshot...") }
                                                viewModel.downloadCloudSnapshot(
                                                    fileId = snapId,
                                                    onConsentRequired = { pi ->
                                                        viewModel.grantFilePickerImmunity()
                                                        pendingConnectedEmailForConsent = uiState.connectedGoogleEmail
                                                        driveConsentLauncher.launch(IntentSenderRequest.Builder(pi).build())
                                                    }
                                                ) { file, err ->
                                                    if (file != null) {
                                                        lastRestoreCloudFile?.let { runCatching { it.delete() } }
                                                        lastRestoreCloudFile = file
                                                        lastRestoreBackupUri = null
                                                        inspectCloudFileWithPassword(file, pwd)
                                                    } else {
                                                        java.util.Arrays.fill(pwd, '\u0000')
                                                        scope.launch { snackbarHostState.showSnackbar(err ?: "Could not download backup.") }
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Text("Download & Restore")
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = {
                                            cloudRestorePassword = ""
                                            showCloudRestorePasswordDialog = false
                                        }
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            )
                        }

                        val friendlyRestoreError = uiState.pendingRestoreError
                        if (friendlyRestoreError != null) {
                            val canRetrySameSource = friendlyRestoreError.canRetryPassword &&
                                (lastRestoreCloudFile != null || lastRestoreBackupUri != null)
                            AlertDialog(
                                onDismissRequest = {
                                    viewModel.dismissRestoreError()
                                },
                                title = { Text(friendlyRestoreError.title) },
                                text = { Text(friendlyRestoreError.message, style = MaterialTheme.typography.bodyMedium) },
                                confirmButton = {
                                    if (canRetrySameSource) {
                                        Button(
                                            onClick = {
                                                viewModel.dismissRestoreError()
                                                retryRestorePassword = ""
                                                showRetryRestorePasswordDialog = true
                                            }
                                        ) {
                                            Text("Try again")
                                        }
                                    } else {
                                        Button(
                                            onClick = {
                                                viewModel.dismissRestoreError()
                                                lastRestoreCloudFile?.let { runCatching { it.delete() } }
                                                lastRestoreCloudFile = null
                                            }
                                        ) {
                                            Text("OK")
                                        }
                                    }
                                },
                                dismissButton = {
                                    if (canRetrySameSource) {
                                        TextButton(
                                            onClick = {
                                                viewModel.dismissRestoreError()
                                                lastRestoreCloudFile?.let { runCatching { it.delete() } }
                                                lastRestoreCloudFile = null
                                                lastRestoreBackupUri = null
                                            }
                                        ) {
                                            Text(if (friendlyRestoreError.canChooseAnotherFile) "Choose another backup" else "Cancel")
                                        }
                                    }
                                }
                            )
                        }

                        if (showRetryRestorePasswordDialog && (!uiState.isVaultInitialized || uiState.isUnlocked)) {
                            var retryError by remember { mutableStateOf<String?>(null) }
                            AlertDialog(
                                onDismissRequest = {
                                    retryRestorePassword = ""
                                    showRetryRestorePasswordDialog = false
                                },
                                title = { Text("Enter Backup Password") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            "Re-enter the password for the selected backup file:",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        OutlinedTextField(
                                            value = retryRestorePassword,
                                            onValueChange = { retryRestorePassword = it; retryError = null },
                                            label = { Text("Backup Password") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (retryError != null) {
                                            Text(retryError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            if (retryRestorePassword.isEmpty()) {
                                                retryError = "Password cannot be empty."
                                            } else {
                                                val pwdChars = retryRestorePassword.toCharArray()
                                                retryRestorePassword = ""
                                                showRetryRestorePasswordDialog = false
                                                val cloudFile = lastRestoreCloudFile
                                                val localUri = lastRestoreBackupUri
                                                when {
                                                    cloudFile != null && cloudFile.exists() -> inspectCloudFileWithPassword(cloudFile, pwdChars)
                                                    localUri != null -> inspectLocalUriWithPassword(localUri, pwdChars)
                                                    else -> {
                                                        java.util.Arrays.fill(pwdChars, '\u0000')
                                                        scope.launch { snackbarHostState.showSnackbar("Choose the backup file again.") }
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Text("Unlock Backup")
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = {
                                            retryRestorePassword = ""
                                            showRetryRestorePasswordDialog = false
                                        }
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            )
                        }

                        val incomingShareDraft = uiState.pendingShareDraft
                        // Update notifications live above navigation, not on the update screen.
                        // Never display them over a locked vault or interfere with lock timing.
                        if (uiState.isVaultInitialized && uiState.isUnlocked &&
                            uiState.currentSecondary !is SecondaryDestination.OtaUpdates &&
                            incomingShareDraft == null && uiState.pendingRestorePayload == null &&
                            uiState.backupProgressRatio == null && !uiState.isLoading) {
                            val available = otaState as? OtaState.UpdateAvailable
                            if (available?.showPromptDialog == true && uiState.automaticOtaCheckEnabled) {
                                AlertDialog(
                                    onDismissRequest = { viewModel.dismissUpdateReminder() },
                                    title = { Text("Update available") },
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text("Private Vault ${available.manifest.versionName} is ready to download.")
                                            Text(
                                                "${available.channel.label} Channel • ${available.priority.label}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            if (available.manifest.releaseNotes.isNotBlank()) {
                                                Text(available.manifest.releaseNotes.take(1200))
                                            }
                                        }
                                    },
                                    confirmButton = {
                                        Button(onClick = {
                                            viewModel.dismissUpdateReminder()
                                            viewModel.navigateToSecondary(SecondaryDestination.OtaUpdates)
                                            viewModel.startUpdateDownload(available.manifest)
                                        }) { Text("Update now") }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { viewModel.dismissUpdateReminder() }) { Text("Later") }
                                    }
                                )
                            } else if (showPendingUpdateReminder && otaState.pendingManifest != null) {
                                val pending = otaState.pendingManifest!!
                                AlertDialog(
                                    onDismissRequest = { viewModel.dismissUpdateReminder() },
                                    title = { Text("Update downloaded") },
                                    text = {
                                        Text(
                                            if (otaState is OtaState.ReadyToInstall)
                                                "Private Vault ${pending.versionName} is verified and ready to install. No need to download it again."
                                            else
                                                "Private Vault ${pending.versionName} is downloaded. Continue to finish Android's installation permission step."
                                        )
                                    },
                                    confirmButton = {
                                        Button(onClick = {
                                            viewModel.navigateToSecondary(SecondaryDestination.OtaUpdates)
                                        }) { Text("Continue update") }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { viewModel.dismissUpdateReminder() }) { Text("Later") }
                                    }
                                )
                            } else if (uiState.activeDialogAnnouncement != null &&
                                uiState.currentSecondary is SecondaryDestination.None
                            ) {
                                val dlg = uiState.activeDialogAnnouncement!!
                                AlertDialog(
                                    onDismissRequest = { viewModel.dismissAnnouncement(dlg) },
                                    title = { Text(dlg.title) },
                                    text = { Text(dlg.message) },
                                    confirmButton = {
                                        Button(onClick = { viewModel.dismissAnnouncement(dlg) }) {
                                            Text("OK")
                                        }
                                    }
                                )
                            }
                        }

                        if (uiState.isVaultInitialized && uiState.isUnlocked && incomingShareDraft != null) {
                            AlertDialog(
                                onDismissRequest = {
                                    if (!incomingShareDraft.isSaving) {
                                        viewModel.dismissPendingShareDraft(incomingShareDraft.id)
                                    }
                                },
                                title = { Text("Save to Private Vault") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            FilterChip(
                                                selected = !incomingShareDraft.saveAsLink,
                                                onClick = { viewModel.updatePendingShareDraft(incomingShareDraft.id, saveAsLink = false) },
                                                label = { Text("Note") }
                                            )
                                            FilterChip(
                                                selected = incomingShareDraft.saveAsLink,
                                                onClick = { viewModel.updatePendingShareDraft(incomingShareDraft.id, saveAsLink = true) },
                                                label = { Text("Secure Link") }
                                            )
                                        }
                                        OutlinedTextField(
                                            value = incomingShareDraft.title,
                                            onValueChange = { viewModel.updatePendingShareDraft(incomingShareDraft.id, title = it) },
                                            label = { Text("Title") },
                                            enabled = !incomingShareDraft.isSaving,
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = incomingShareDraft.content,
                                            onValueChange = { viewModel.updatePendingShareDraft(incomingShareDraft.id, content = it) },
                                            label = { Text(if (incomingShareDraft.saveAsLink) "URL" else "Note Content") },
                                            enabled = !incomingShareDraft.isSaving,
                                            maxLines = 5,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (incomingShareDraft.errorMessage != null) {
                                            Text(
                                                incomingShareDraft.errorMessage!!,
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        enabled = !incomingShareDraft.isSaving,
                                        onClick = { viewModel.savePendingShareDraft(incomingShareDraft.id) }
                                    ) {
                                        Text(if (incomingShareDraft.isSaving) "Saving..." else "Save")
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        enabled = !incomingShareDraft.isSaving,
                                        onClick = { viewModel.dismissPendingShareDraft(incomingShareDraft.id) }
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingSendIntent(intent)
    }

    private fun handleIncomingSendIntent(intent: Intent?) {
        val isPlainText = intent?.type?.substringBefore(';')?.trim().equals("text/plain", ignoreCase = true)
        if (intent?.action == Intent.ACTION_SEND && isPlainText) {
            val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            if (sharedText.isNotBlank()) {
                viewModel.setPendingSharedText(sharedText)
            }
            consumeIncomingSendIntent(intent)
        }
    }

    private fun consumeIncomingSendIntent(intent: Intent) {
        intent.removeExtra(Intent.EXTRA_TEXT)
        intent.removeExtra(Intent.EXTRA_SUBJECT)
        intent.removeExtra(Intent.EXTRA_HTML_TEXT)
        intent.clipData = null
        intent.action = Intent.ACTION_MAIN
        intent.type = null
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        runCatching { viewModel.refreshLockoutState() }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(screenOffReceiver) }
    }
}
