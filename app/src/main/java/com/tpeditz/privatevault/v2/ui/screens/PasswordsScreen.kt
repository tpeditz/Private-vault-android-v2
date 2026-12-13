package com.tpeditz.privatevault.v2.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.tpeditz.privatevault.v2.ui.components.VaultSearch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.tpeditz.privatevault.v2.ui.LoginDraft
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.data.CustomCredentialField
import com.tpeditz.privatevault.v2.data.PasswordHistoryEntry
import com.tpeditz.privatevault.v2.data.VaultFolder
import com.tpeditz.privatevault.v2.security.OfflinePasswordStrengthEstimator
import com.tpeditz.privatevault.v2.security.PasswordGeneratorEngine
import com.tpeditz.privatevault.v2.ui.SecondaryDestination
import com.tpeditz.privatevault.v2.ui.VaultUiState
import com.tpeditz.privatevault.v2.ui.theme.JetBrainsMono
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.Checkbox
import com.tpeditz.privatevault.v2.ui.SelectionScope
import com.tpeditz.privatevault.v2.ui.components.BulkDeleteConfirmDialog
import com.tpeditz.privatevault.v2.ui.components.BulkProgressBanner
import com.tpeditz.privatevault.v2.ui.components.VaultSelectionBar

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PasswordsScreen(
    uiState: VaultUiState,
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onSaveCredential: (CredentialRecord) -> Unit,
    onDeleteCredential: (String, Boolean) -> Unit,
    onRestoreCredential: (String) -> Unit,
    onCopyPassword: (String, String) -> Unit,
    onSearchChange: (String) -> Unit,
    onPickCsvFile: () -> Unit,
    onRestoreSelected: (Set<String>) -> Unit = {},
    onEnterSelectionMode: (SelectionScope, String?) -> Unit = { _, _ -> },
    onToggleSelection: (SelectionScope, String) -> Unit = { _, _ -> },
    onSelectAll: (SelectionScope, List<String>) -> Unit = { _, _ -> },
    onNarrowSelection: (SelectionScope, Set<String>) -> Unit = { _, _ -> },
    onClearSelection: () -> Unit = {},
    onDeleteSelected: (SelectionScope, List<String>, Boolean) -> Unit = { _, _, _ -> },
    onCancelBulkOperation: () -> Unit = {}
) {
    var selectedFilter by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("All") }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    var showMenu by remember { mutableStateOf(false) }
    var showBulkDeleteConfirm by remember { mutableStateOf(false) }

    val filteredCredentials = remember(uiState.credentials, selectedFolderId, selectedFilter, uiState.searchQuery) {
        uiState.credentials.filter { cred ->
            if (selectedFolderId != null && cred.folderId != selectedFolderId) return@filter false
            when (selectedFilter) {
                "Favorites" -> cred.isFavorite && !cred.isTrashed
                "Archived" -> cred.isArchived && !cred.isTrashed
                "Trash" -> cred.isTrashed
                else -> !cred.isTrashed && !cred.isArchived
            }
        }.filter { cred ->
            if (uiState.searchQuery.isBlank()) true else {
                cred.serviceName.contains(uiState.searchQuery, ignoreCase = true) ||
                    cred.username.contains(uiState.searchQuery, ignoreCase = true) ||
                    cred.accountLabel.contains(uiState.searchQuery, ignoreCase = true) ||
                    cred.websiteUrl.contains(uiState.searchQuery, ignoreCase = true)
            }
        }.sortedWith(
            compareByDescending<CredentialRecord> { it.isPinned }
                .thenBy { it.serviceName.lowercase() }
        )
    }

    val isSelectionActive = uiState.selectionScope == SelectionScope.PASSWORDS
    val visibleCredentialIds = remember(filteredCredentials) { filteredCredentials.map { it.id } }

    val selectedVisible = remember(uiState.selectedIds, visibleCredentialIds) {
        uiState.selectedIds.intersect(visibleCredentialIds.toSet())
    }
    androidx.compose.runtime.LaunchedEffect(isSelectionActive, visibleCredentialIds) {
        if (isSelectionActive) {
            onNarrowSelection(SelectionScope.PASSWORDS, visibleCredentialIds.toSet())
        }
    }

    androidx.compose.runtime.LaunchedEffect(selectedFilter, selectedFolderId, uiState.searchQuery) {
        showBulkDeleteConfirm = false
    }

    Scaffold(
        topBar = {
            if (isSelectionActive) {
                val visibleIds = visibleCredentialIds
                VaultSelectionBar(
                    selectedCount = selectedVisible.size,
                    allSelected = visibleIds.isNotEmpty() && uiState.selectedIds.containsAll(visibleIds),
                    onToggleSelectAll = { onSelectAll(SelectionScope.PASSWORDS, visibleIds) },
                    onDeleteSelected = { showBulkDeleteConfirm = true },
                    onClearSelection = onClearSelection,
                    onRestore = if (selectedFilter == "Trash") ({
                        onRestoreSelected(selectedVisible)
                    }) else null
                )
            } else TopAppBar(
                title = {
                    Text("Logins", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                },
                actions = {
                    if (!isSelectionActive && filteredCredentials.isNotEmpty()) {
                        IconButton(onClick = { onEnterSelectionMode(SelectionScope.PASSWORDS, null) }) {
                            Icon(Icons.Rounded.SelectAll, "Select")
                        }
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }) { Icon(Icons.Rounded.MoreVert, "More options") }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(text = { Text("Password tools") },
                                leadingIcon = { Icon(Icons.Rounded.Security, null) },
                                onClick = { showMenu = false; onNavigateToSecondary(SecondaryDestination.Tools) })
                            DropdownMenuItem(text = { Text("Authenticator") },
                                leadingIcon = { Icon(Icons.Rounded.Timer, null) },
                                onClick = { showMenu = false; onNavigateToSecondary(SecondaryDestination.Authenticator) })
                            DropdownMenuItem(text = { Text("Import CSV") },
                                leadingIcon = { Icon(Icons.Rounded.UploadFile, null) },
                                onClick = { showMenu = false; onPickCsvFile() })
                        }
                    }
                    if (selectedFilter != "Trash") {
                        androidx.compose.material3.FilledIconButton(
                            onClick = { onNavigateToSecondary(SecondaryDestination.PasswordEditor()) }
                        ) { Icon(Icons.Rounded.Add, "New Password") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            // Search Input
            VaultSearch(uiState.searchQuery, "Search logins", onSearchChange)

            // Filter Chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val filters = listOf("All", "Favorites", "Archived", "Trash")
                items(filters) { f ->
                    FilterChip(
                        selected = selectedFilter == f,
                        onClick = {
                            if (isSelectionActive) onClearSelection()
                            selectedFilter = f
                            selectedFolderId = null
                        },
                        label = { Text(f) }
                    )
                }

                val credFolders = uiState.folders.filter { it.scope.name == "CREDENTIALS" }
                items(credFolders) { folder ->
                    FilterChip(
                        selected = selectedFolderId == folder.id,
                        onClick = {
                            if (isSelectionActive) onClearSelection()
                            selectedFolderId = if (selectedFolderId == folder.id) null else folder.id
                        },
                        label = { Text(folder.name) },
                        leadingIcon = {
                            Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    )
                }
            }

            uiState.bulkProgress?.let { progress ->
                BulkProgressBanner(progress = progress, onCancel = onCancelBulkOperation)
            }



            if (filteredCredentials.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (uiState.searchQuery.isNotBlank()) "No credentials match your search" else emptyFilterText(selectedFilter, selectedFolderId, "passwords"),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredCredentials, key = { it.id }) { cred ->
                        val isSelected = isSelectionActive && uiState.selectedIds.contains(cred.id)
                        CredentialCardItem(
                            credential = cred,
                            isSelectionMode = isSelectionActive,
                            isSelected = isSelected,
                            onClick = {
                                if (isSelectionActive) {
                                    onToggleSelection(SelectionScope.PASSWORDS, cred.id)
                                } else if (cred.isTrashed) {
                                    onEnterSelectionMode(SelectionScope.PASSWORDS, cred.id)
                                } else {
                                    onNavigateToSecondary(SecondaryDestination.PasswordEditor(cred.id))
                                }
                            },
                            onLongClick = {
                                if (!isSelectionActive) {
                                    onEnterSelectionMode(SelectionScope.PASSWORDS, cred.id)
                                } else {
                                    onToggleSelection(SelectionScope.PASSWORDS, cred.id)
                                }
                            },
                            onRestore = { onRestoreCredential(cred.id) },
                            onCopyPassword = { onCopyPassword(cred.serviceName, cred.password) }
                        )
                    }
                }
            }
        }
    }

    if (showBulkDeleteConfirm && isSelectionActive && selectedVisible.isNotEmpty()) {
        val permanent = selectedFilter == "Trash"
        BulkDeleteConfirmDialog(
            count = selectedVisible.size,
            movesToTrash = !permanent,
            onConfirm = {
                showBulkDeleteConfirm = false
                onDeleteSelected(SelectionScope.PASSWORDS, selectedVisible.toList(), permanent)
            },
            onDismiss = { showBulkDeleteConfirm = false }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CredentialCardItem(
    credential: CredentialRecord,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onRestore: () -> Unit = {},
    onCopyPassword: () -> Unit
) {
    var isRevealed by remember(credential.id, isSelectionMode, credential.isTrashed) { mutableStateOf(false) }

    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isSelectionMode) Modifier.semantics { selected = isSelected } else Modifier)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = androidx.compose.animation.animateColorAsState(
                if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                label = "Selection tint"
            ).value
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelectionMode) {
                Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Checkbox(checked = isSelected, onCheckedChange = null)
                }
                Spacer(modifier = Modifier.width(14.dp))
            } else {
                // Neutral Avatar placeholder based on first letter of service
                val initial = credential.serviceName.firstOrNull()?.uppercase() ?: "K"
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = initial,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = credential.serviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (credential.username.isNotBlank()) {
                    Text(
                        text = credential.username,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (isRevealed) credential.password else "••••••••••••",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = JetBrainsMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!isSelectionMode && credential.isTrashed) {
                TextButton(onClick = onRestore) { Text("Restore") }
            } else if (!isSelectionMode) {
                IconButton(onClick = { isRevealed = !isRevealed }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = if (isRevealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (isRevealed) "Hide password" else "Reveal password",
                        modifier = Modifier.size(24.dp)
                    )
                }

                IconButton(onClick = onCopyPassword, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "Copy password",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PasswordEditorScreen(
    credentialId: String?,
    uiState: VaultUiState,
    onSaveCredential: (CredentialRecord, (String?) -> Unit) -> Unit,
    onDeleteCredential: (String) -> Unit,
    onRestorePassword: (String, PasswordHistoryEntry) -> Unit,
    onCopyPassword: (String, String) -> Unit,
    onBack: () -> Unit,
    retained: LoginDraft? = null
) {
    val draft = retained ?: remember(credentialId) { LoginDraft(uiState.credentials.find { it.id == credentialId }) }
    androidx.compose.runtime.LaunchedEffect(draft, draft.saved.value) {
        if (draft.saved.value) onBack()
    }
    val existing = draft.original
    var serviceName by draft.serviceName
    var accountLabel by draft.accountLabel
    var username by draft.username
    var password by draft.password
    var websiteUrl by draft.websiteUrl
    var notes by draft.notes
    var isFavorite by draft.isFavorite
    var isPinned by draft.isPinned
    var archived by draft.archived
    var folderId by draft.folderId
    var isPasswordVisible by remember(draft) { mutableStateOf(false) }
    var showHistoryDialog by remember(draft) { mutableStateOf(false) }
    var saving by draft.saving
    var error by draft.error
    error?.let { message ->
        androidx.compose.material3.AlertDialog(onDismissRequest = { error = null },
            title = { Text("Couldn’t save") }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } })
    }
    val folders = uiState.folders.filter { it.scope.name == "CREDENTIALS" }
    val dirty = serviceName != existing?.serviceName.orEmpty() || username != existing?.username.orEmpty() ||
        accountLabel != existing?.accountLabel.orEmpty() || password != existing?.password.orEmpty() ||
        websiteUrl != existing?.websiteUrl.orEmpty() || notes != existing?.notes.orEmpty() ||
        isFavorite != (existing?.isFavorite ?: false) || isPinned != (existing?.isPinned ?: false) ||
        archived != (existing?.isArchived ?: false) ||
        folderId != (existing?.folderId ?: com.tpeditz.privatevault.v2.data.VaultFolder.DEFAULT_CREDENTIAL_FOLDER_ID)
    var warning by remember { mutableStateOf("") }
    fun save(allowEmpty: Boolean = false) {
        if (saving) return
        if (serviceName.isBlank()) { error = "Enter a service name."; return }
        if (password.isEmpty() && !allowEmpty) { warning = "empty"; return }
        val base = existing ?: CredentialRecord(serviceName = serviceName, username = username, password = password)
        saving = true
        onSaveCredential(base.copy(serviceName = serviceName, accountLabel = accountLabel, username = username,
            password = password, websiteUrl = websiteUrl, notes = notes, isFavorite = isFavorite,
            isPinned = isPinned, isArchived = archived, folderId = folderId,
            folderName = folders.find { it.id == folderId }?.name ?: base.folderName,
            customFields = base.customFields), draft::complete)
    }
    fun generate() {
        val generated = PasswordGeneratorEngine.generate()
        if (generated is PasswordGeneratorEngine.GenerationResult.Success) {
            password = generated.password
            isPasswordVisible = false
        }
    }
    val dismiss = { warning = "" }
    when (warning) {
        "empty" -> ConfirmAction("Save without a password?", "This entry will have no password.", "Save", dismiss) { save(true) }
        "replace" -> ConfirmAction("Generate a new password?", "This replaces the password in your draft.", "Generate", dismiss) { generate() }
        "delete" -> ConfirmAction("Move to Trash?", "You can restore this login from Trash.", "Move to Trash", dismiss) {
            existing?.let { onDeleteCredential(it.id); onBack() }
        }
    }
    val requestBack = EditorGuard(dirty, saving, onBack) { save() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (credentialId == null) "New Credential" else "Edit Credential") },
                navigationIcon = {
                    IconButton(onClick = requestBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (existing != null && existing.passwordHistory.isNotEmpty()) {
                        IconButton(onClick = { showHistoryDialog = true }) {
                            Icon(Icons.Rounded.History, contentDescription = "Password History")
                        }
                    }
                    IconButton(onClick = { isPinned = !isPinned }) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = "Pin",
                            tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        )
                    }
                    IconButton(onClick = { isFavorite = !isFavorite }) {
                        Icon(
                            if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = "Favorite",
                            tint = if (isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                        )
                    }
                    if (existing != null) {
                        IconButton(onClick = {
                            warning = "delete"
                        }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Move login to Trash", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                OutlinedTextField(
                    value = serviceName,
                    onValueChange = { serviceName = it },
                    label = { Text("Service Name (e.g. Google, GitHub)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username / Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = if (isPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row {
                            IconButton(onClick = { isPasswordVisible = !isPasswordVisible }) {
                                Icon(
                                    imageVector = if (isPasswordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (isPasswordVisible) "Mask entry" else "Reveal entry"
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (password.isEmpty()) generate() else warning = "replace"
                                }
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "Generate")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                TextButton(enabled = password.isNotEmpty(), onClick = { onCopyPassword(serviceName, password) }) {
                    Text("Copy password")
                }
                if (password.isNotBlank()) {
                    val strength = OfflinePasswordStrengthEstimator.evaluate(password)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Strength: ${strength.band.label} (${strength.score}/100)",
                        style = MaterialTheme.typography.labelSmall,
                        color = when (strength.band) {
                            OfflinePasswordStrengthEstimator.StrengthBand.CRITICAL -> MaterialTheme.colorScheme.error
                            OfflinePasswordStrengthEstimator.StrengthBand.WEAK -> MaterialTheme.colorScheme.error
                            OfflinePasswordStrengthEstimator.StrengthBand.FAIR -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.primary
                        }
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = websiteUrl,
                    onValueChange = { websiteUrl = it },
                    label = { Text("Website or App URL (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes") },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                FilterChip(selected = archived, onClick = { archived = !archived },
                    label = { Text(if (archived) "Archived" else "Archive") })
                if (folders.size > 1) {
                    Text("Folder")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(folders) { folder ->
                            FilterChip(selected = folderId == folder.id, onClick = { folderId = folder.id },
                                label = { Text(folder.name) })
                        }
                    }
                }
            }
            item {
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = { save() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Credential")
                }
            }
        }
    }

    if (showHistoryDialog && existing != null) {
        val revealedHistoryIds = remember(existing.id) { mutableStateMapOf<String, Boolean>() }
        AlertDialog(
            onDismissRequest = {
                revealedHistoryIds.clear()
                showHistoryDialog = false
            },
            title = { Text("Password History") },
            text = {
                LazyColumn {
                    items(existing.passwordHistory, key = { it.id }) { hist ->
                        val dateStr = SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault())
                            .format(Date(hist.changedAtEpochMs))
                        val isRevealed = revealedHistoryIds[hist.id] == true
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isRevealed) hist.password else "••••••••••••",
                                    fontFamily = JetBrainsMono,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(dateStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { revealedHistoryIds[hist.id] = !isRevealed }) {
                                Icon(
                                    if (isRevealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (isRevealed) "Hide password" else "Show password"
                                )
                            }
                            IconButton(onClick = { onCopyPassword(existing.serviceName, hist.password) }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy")
                            }
                            IconButton(onClick = {
                                password = hist.password
                                isPasswordVisible = false
                                revealedHistoryIds.clear()
                                showHistoryDialog = false
                            }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "Use this password, then save")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    revealedHistoryIds.clear()
                    showHistoryDialog = false
                }) {
                    Text("Close")
                }
            }
        )
    }
}
