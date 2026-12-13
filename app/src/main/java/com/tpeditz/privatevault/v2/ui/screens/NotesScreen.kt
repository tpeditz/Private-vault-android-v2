package com.tpeditz.privatevault.v2.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import com.tpeditz.privatevault.v2.ui.SelectionScope
import com.tpeditz.privatevault.v2.ui.components.BulkDeleteConfirmDialog
import com.tpeditz.privatevault.v2.ui.components.BulkProgressBanner
import com.tpeditz.privatevault.v2.ui.components.VaultSelectionBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.tpeditz.privatevault.v2.ui.NoteDraft
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tpeditz.privatevault.v2.data.ChecklistEntry
import com.tpeditz.privatevault.v2.data.NoteBodyFormat
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.VaultFolder
import com.tpeditz.privatevault.v2.ui.SecondaryDestination
import com.tpeditz.privatevault.v2.ui.VaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun NotesScreen(
    uiState: VaultUiState,
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onSaveNote: (NoteRecord) -> Unit,
    onDeleteNote: (String, Boolean) -> Unit,
    onRestoreNote: (String) -> Unit,
    onToggleChecklist: (String, String) -> Unit,
    onSearchChange: (String) -> Unit,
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
    var showBulkDeleteConfirm by remember { mutableStateOf(false) }

    val filteredNotes = remember(uiState.notes, selectedFolderId, selectedFilter, uiState.searchQuery) {
        uiState.notes.filter { note ->
            // Folder filter
            if (selectedFolderId != null && note.folderId != selectedFolderId) return@filter false

            // Category/Trash filter
            when (selectedFilter) {
                "Favorites" -> note.isFavorite && !note.isTrashed
                "Archived" -> note.isArchived && !note.isTrashed
                "Trash" -> note.isTrashed
                else -> !note.isTrashed && !note.isArchived
            }
        }.filter { note ->
            if (uiState.searchQuery.isBlank()) true else {
                note.title.contains(uiState.searchQuery, ignoreCase = true) ||
                    note.body.contains(uiState.searchQuery, ignoreCase = true) ||
                    note.checklistItems.any { it.text.contains(uiState.searchQuery, true) } ||
                    note.tags.any { it.contains(uiState.searchQuery, ignoreCase = true) }
            }
        }.sortedWith(
            compareByDescending<NoteRecord> { it.isPinned }
                .thenByDescending { it.updatedAtEpochMs }
        )
    }

    val isSelectionActive = uiState.selectionScope == SelectionScope.NOTES
    val visibleNoteIds = remember(filteredNotes) { filteredNotes.map { it.id } }

    val selectedVisible = remember(uiState.selectedIds, visibleNoteIds) {
        uiState.selectedIds.intersect(visibleNoteIds.toSet())
    }
    androidx.compose.runtime.LaunchedEffect(isSelectionActive, visibleNoteIds) {
        if (isSelectionActive) {
            onNarrowSelection(SelectionScope.NOTES, visibleNoteIds.toSet())
        }
    }

    androidx.compose.runtime.LaunchedEffect(selectedFilter, selectedFolderId, uiState.searchQuery) {
        showBulkDeleteConfirm = false
    }

    Scaffold(
        topBar = {
            if (isSelectionActive) {
                val visibleIds = visibleNoteIds
                VaultSelectionBar(
                    selectedCount = selectedVisible.size,
                    allSelected = visibleIds.isNotEmpty() && uiState.selectedIds.containsAll(visibleIds),
                    onToggleSelectAll = { onSelectAll(SelectionScope.NOTES, visibleIds) },
                    onDeleteSelected = { showBulkDeleteConfirm = true },
                    onClearSelection = onClearSelection,
                    onRestore = if (selectedFilter == "Trash") ({
                        onRestoreSelected(selectedVisible)
                    }) else null
                )
            } else TopAppBar(
                title = {
                    Text(
                        text = "Notes",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                actions = {
                    if (!isSelectionActive && filteredNotes.isNotEmpty()) {
                        IconButton(onClick = { onEnterSelectionMode(SelectionScope.NOTES, null) }) {
                            Icon(Icons.Rounded.SelectAll, "Select")
                        }
                    }
                    if (selectedFilter != "Trash") androidx.compose.material3.FilledIconButton(
                        onClick = { onNavigateToSecondary(SecondaryDestination.NoteEditor()) }
                    ) { Icon(Icons.Rounded.Add, "New Note") }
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
            VaultSearch(uiState.searchQuery, "Search notes", onSearchChange)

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

                // Custom Folders
                val noteFolders = uiState.folders.filter { it.scope.name == "NOTES" }
                items(noteFolders) { folder ->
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



            if (filteredNotes.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (uiState.searchQuery.isNotBlank()) "No notes match your search" else emptyFilterText(selectedFilter, selectedFolderId, "notes"),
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
                    items(filteredNotes, key = { it.id }) { note ->
                        val isSelected = isSelectionActive && uiState.selectedIds.contains(note.id)
                        NoteCardItem(
                            note = note,
                            isSelectionMode = isSelectionActive,
                            isSelected = isSelected,
                            onClick = {
                                if (isSelectionActive) {
                                    onToggleSelection(SelectionScope.NOTES, note.id)
                                } else if (note.isTrashed) {
                                    onEnterSelectionMode(SelectionScope.NOTES, note.id)
                                } else {
                                    onNavigateToSecondary(SecondaryDestination.NoteEditor(note.id))
                                }
                            },
                            onLongClick = {
                                if (!isSelectionActive) {
                                    onEnterSelectionMode(SelectionScope.NOTES, note.id)
                                } else {
                                    onToggleSelection(SelectionScope.NOTES, note.id)
                                }
                            },
                            onToggleChecklist = { entryId -> onToggleChecklist(note.id, entryId) },
                            onDelete = { onDeleteNote(note.id, false) },
                            onRestore = { onRestoreNote(note.id) }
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
                onDeleteSelected(SelectionScope.NOTES, selectedVisible.toList(), permanent)
            },
            onDismiss = { showBulkDeleteConfirm = false }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NoteCardItem(
    note: NoteRecord,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onToggleChecklist: (String) -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit
) {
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
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isSelectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = null
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = note.title.ifBlank { "Untitled Note" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (note.isPinned) {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = "Pinned",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                if (note.isFavorite) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = "Favorite",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            when (note.format) {
                NoteBodyFormat.CHECKLIST -> {
                    val previewItems = note.checklistItems.take(3)
                    previewItems.forEach { entry ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 2.dp)
                        ) {
                            Checkbox(
                                checked = entry.isChecked,
                                onCheckedChange = if (isSelectionMode || note.isTrashed) null else ({ _: Boolean -> onToggleChecklist(entry.id) }),
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = entry.text,
                                style = MaterialTheme.typography.bodyMedium,
                                textDecoration = if (entry.isChecked) TextDecoration.LineThrough else TextDecoration.None,
                                color = if (entry.isChecked) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (note.checklistItems.size > 3) {
                        Text(
                            text = "+ ${note.checklistItems.size - 3} more items",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    if (note.body.isNotBlank()) {
                        Text(
                            text = note.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val dateStr = SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(note.updatedAtEpochMs))
                Text(
                    text = dateStr,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (note.isTrashed && !isSelectionMode) {
                    Row {
                        IconButton(onClick = onRestore, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.RestoreFromTrash, contentDescription = "Restore", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteEditorScreen(
    noteId: String?,
    uiState: VaultUiState,
    onSaveNote: (NoteRecord, (Boolean, String?) -> Unit) -> Unit,
    onDeleteNote: (String) -> Unit,
    onBack: () -> Unit,
    retained: NoteDraft? = null
) {
    val draft = retained ?: remember(noteId) { NoteDraft(uiState.notes.find { it.id == noteId }) }
    androidx.compose.runtime.LaunchedEffect(draft, draft.saved.value) {
        if (draft.saved.value) onBack()
    }
    val existingNote = draft.original
    val stableNoteId = draft.id
    val initialCreatedAtEpochMs = draft.createdAt
    val initialTitle = remember(noteId) { existingNote?.title.orEmpty() }
    val initialBody = remember(noteId) { existingNote?.body.orEmpty() }
    val initialFormat = remember(noteId) { existingNote?.format ?: NoteBodyFormat.PLAIN_TEXT }
    val initialPinned = remember(noteId) { existingNote?.isPinned ?: false }
    val initialFavorite = remember(noteId) { existingNote?.isFavorite ?: false }
    val initialChecklist = remember(noteId) { existingNote?.checklistItems.orEmpty() }

    var title by draft.title
    var body by draft.body
    var format by draft.format
    var isPinned by draft.pinned
    var isFavorite by draft.favorite
    val checklistEntries = draft.checklist
    var newChecklistText by draft.pending
    var isSaving by draft.saving
    var saveError by draft.error
    var showUnsavedDialog by remember(noteId) { mutableStateOf(false) }
    var archived by draft.archived
    var confirmTrash by remember { mutableStateOf(false) }
    if (confirmTrash && existingNote != null) {
        ConfirmAction("Move note to Trash?", "You can restore it from Trash.", "Move to Trash", { confirmTrash = false }) {
            onDeleteNote(existingNote.id)
            onBack()
        }
    }
    val hasUnsavedChanges =
        archived != (existingNote?.isArchived ?: false) ||
        title != initialTitle ||
            body != initialBody ||
            format != initialFormat ||
            checklistEntries.toList() != initialChecklist ||
            isPinned != initialPinned ||
            isFavorite != initialFavorite ||
            newChecklistText.isNotBlank()

    fun attemptBackNavigation() {
        if (isSaving) return
        if (hasUnsavedChanges) {
            showUnsavedDialog = true
        } else {
            onBack()
        }
    }

    fun performExplicitSave() {
        if (isSaving) return
        val hasPendingChecklistInput = format == NoteBodyFormat.CHECKLIST && newChecklistText.isNotBlank()
        if (title.isBlank() && body.isBlank() && checklistEntries.isEmpty() && !hasPendingChecklistInput) {
            saveError = "Enter a note title, body, or checklist item before saving."
            return
        }
        if (hasPendingChecklistInput) {
            checklistEntries.add(ChecklistEntry(text = newChecklistText.trim()))
            newChecklistText = ""
        }
        isSaving = true
        saveError = null
        val base = existingNote ?: NoteRecord(
            id = stableNoteId,
            title = title,
            body = body,
            createdAtEpochMs = initialCreatedAtEpochMs
        )
        val record = base.copy(
            id = stableNoteId,
            title = title.ifBlank { "Untitled Note" },
            body = body,
            format = format,
            checklistItems = checklistEntries.toList(),
            isPinned = isPinned,
            isFavorite = isFavorite,
            isArchived = archived,
            createdAtEpochMs = initialCreatedAtEpochMs,
            updatedAtEpochMs = System.currentTimeMillis()
        )
        onSaveNote(record) { success, errorMessage ->
            draft.complete(if (success) null else errorMessage ?: "Could not save note.")
        }
    }

    BackHandler {
        attemptBackNavigation()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (noteId == null) "New Note" else "Edit Note") },
                navigationIcon = {
                    IconButton(onClick = { attemptBackNavigation() }, enabled = !isSaving) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            isPinned = !isPinned
                            saveError = null
                        },
                        enabled = !isSaving
                    ) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = "Pin",
                            tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        )
                    }
                    IconButton(
                        onClick = {
                            isFavorite = !isFavorite
                            saveError = null
                        },
                        enabled = !isSaving
                    ) {
                        Icon(
                            if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = "Favorite",
                            tint = if (isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                        )
                    }
                    if (existingNote != null) {
                        IconButton(
                            onClick = {
                                confirmTrash = true
                            },
                            enabled = !isSaving
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Move note to Trash", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            // Format Selector Tabs
            TabRow(
                selectedTabIndex = format.ordinal,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
            ) {
                Tab(
                    selected = format == NoteBodyFormat.PLAIN_TEXT,
                    onClick = { if (!isSaving) { format = NoteBodyFormat.PLAIN_TEXT; saveError = null } },
                    text = { Text("Plain Text") }
                )
                Tab(
                    selected = format == NoteBodyFormat.CHECKLIST,
                    onClick = { if (!isSaving) { format = NoteBodyFormat.CHECKLIST; saveError = null } },
                    text = { Text("Checklist") }
                )
                Tab(
                    selected = format == NoteBodyFormat.MARKDOWN,
                    onClick = { if (!isSaving) { format = NoteBodyFormat.MARKDOWN; saveError = null } },
                    text = { Text("Markdown") }
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    saveError = null
                },
                label = { Text("Title") },
                enabled = !isSaving,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(14.dp))

            when (format) {
                NoteBodyFormat.CHECKLIST -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newChecklistText,
                            onValueChange = {
                                newChecklistText = it
                                saveError = null
                            },
                            placeholder = { Text("Add checklist item...") },
                            enabled = !isSaving,
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        IconButton(
                            onClick = {
                                if (newChecklistText.isNotBlank()) {
                                    checklistEntries.add(ChecklistEntry(text = newChecklistText.trim()))
                                    newChecklistText = ""
                                    saveError = null
                                }
                            },
                            enabled = !isSaving
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Add Item")
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        items(checklistEntries, key = { it.id }) { entry ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Checkbox(
                                    checked = entry.isChecked,
                                    enabled = !isSaving,
                                    onCheckedChange = { checked ->
                                        val idx = checklistEntries.indexOf(entry)
                                        if (idx >= 0) {
                                            checklistEntries[idx] = entry.copy(isChecked = checked)
                                            saveError = null
                                        }
                                    }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = entry.text,
                                    style = MaterialTheme.typography.bodyLarge,
                                    textDecoration = if (entry.isChecked) TextDecoration.LineThrough else TextDecoration.None,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        checklistEntries.remove(entry)
                                        saveError = null
                                    },
                                    enabled = !isSaving
                                ) {
                                    Icon(Icons.Rounded.Clear, contentDescription = "Remove")
                                }
                            }
                        }
                    }
                }
                else -> {
                    OutlinedTextField(
                        value = body,
                        onValueChange = {
                            body = it
                            saveError = null
                        },
                        label = { Text(if (format == NoteBodyFormat.MARKDOWN) "Markdown Body" else "Note Body") },
                        enabled = !isSaving,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }

            FilterChip(selected = archived, enabled = !isSaving, onClick = { archived = !archived },
                label = { Text(if (archived) "Archived" else "Archive") })
            if (saveError != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = saveError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val statusLabel = when {
                    isSaving -> "Saving..."
                    hasUnsavedChanges -> "Unsaved changes"
                    existingNote == null -> "Not yet saved"
                    else -> "No unsaved changes"
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = { performExplicitSave() },
                    enabled = !isSaving
                ) {
                    Text(if (isSaving) "Saving..." else "Save Note")
                }
            }
        }
    }

    if (showUnsavedDialog) {
        AlertDialog(
            onDismissRequest = { if (!isSaving) showUnsavedDialog = false },
            title = { Text("Save changes?") },
            text = { Text("You have unsaved changes in this note.") },
            confirmButton = {
                Button(
                    onClick = {
                        showUnsavedDialog = false
                        performExplicitSave()
                    },
                    enabled = !isSaving
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            showUnsavedDialog = false
                            onBack()
                        },
                        enabled = !isSaving
                    ) {
                        Text("Discard")
                    }
                    TextButton(
                        onClick = { showUnsavedDialog = false },
                        enabled = !isSaving
                    ) {
                        Text("Keep editing")
                    }
                }
            }
        )
    }
}
