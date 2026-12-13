package com.tpeditz.privatevault.v2.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.tpeditz.privatevault.v2.ui.LinkDraft
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Arrays
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tpeditz.privatevault.v2.data.DocumentRecord
import com.tpeditz.privatevault.v2.data.MediaKind
import com.tpeditz.privatevault.v2.data.MediaRecord
import com.tpeditz.privatevault.v2.data.SecureLinkCategory
import com.tpeditz.privatevault.v2.data.SecureLinkRecord
import com.tpeditz.privatevault.v2.ui.SecondaryDestination
import com.tpeditz.privatevault.v2.ui.VaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import com.tpeditz.privatevault.v2.ui.SelectionScope
import com.tpeditz.privatevault.v2.ui.components.BulkDeleteConfirmDialog
import com.tpeditz.privatevault.v2.ui.components.BulkExportDisclosureDialog
import com.tpeditz.privatevault.v2.ui.components.BulkProgressBanner
import com.tpeditz.privatevault.v2.ui.components.VaultSelectionBar

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MediaScreen(
    uiState: VaultUiState,
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onPickMedia: () -> Unit,
    onPickDocument: () -> Unit,
    onDeleteMedia: (String) -> Unit,
    onDeleteDocument: (String) -> Unit,
    onDeleteLink: (String) -> Unit,
    onMoveToAlbum: (Set<String>, String) -> Unit = { _, _ -> },
    onCreateAlbum: (String) -> Unit = {},
    onDeleteAlbum: (String) -> Unit = {},
    onLoadThumbnail: (suspend (MediaRecord) -> ByteArray?)? = null,
    onEnterSelectionMode: (SelectionScope, String?) -> Unit = { _, _ -> },
    onToggleSelection: (SelectionScope, String) -> Unit = { _, _ -> },
    onSelectAll: (SelectionScope, List<String>) -> Unit = { _, _ -> },
    onClearSelection: () -> Unit = {},
    onDeleteSelected: (SelectionScope, List<String>, Boolean) -> Unit = { _, _, _ -> },
    onSaveSelectedToGallery: (List<MediaRecord>) -> Unit = {},
    onExportSelectedToFiles: (SelectionScope, List<String>) -> Unit = { _, _ -> },
    onCancelBulkOperation: () -> Unit = {}
) {
    var selectedTab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) } // 0: Photos & Videos, 1: Documents, 2: Links, 3: Albums
    var showCreateAlbumDialog by remember { mutableStateOf(false) }
    var showBulkDeleteConfirm by remember { mutableStateOf(false) }
    var pendingExportAction by remember { mutableStateOf<String?>(null) } // "gallery" | "files"

    var openAlbum by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var moveDialog by remember { mutableStateOf(false) }
    var pendingRemoval by remember { mutableStateOf<Pair<String, String>?>(null) }
    val album = uiState.albums.find { it.id == openAlbum }
    val visibleMedia = remember(uiState.media, album) {
        if (album == null) uiState.media else uiState.media.filter { it.albumId == album.id }
    }
    pendingRemoval?.let { (kind, id) ->
        ConfirmAction("Delete $kind permanently?",
            if (kind == "album") "Your photos and videos will stay in the vault." else "This cannot be undone.",
            "Delete permanently", { pendingRemoval = null }) {
            when (kind) {
                "document" -> onDeleteDocument(id)
                "link" -> onDeleteLink(id)
                "album" -> onDeleteAlbum(id)
            }
        }
    }
    if (moveDialog) androidx.compose.material3.AlertDialog(
        onDismissRequest = { moveDialog = false },
        title = { Text("Move to album") },
        text = {
            LazyColumn {
                items(uiState.albums, key = { it.id }) { destination ->
                    TextButton(onClick = {
                        moveDialog = false
                        onMoveToAlbum(uiState.selectedIds, destination.id)
                    }, modifier = Modifier.fillMaxWidth()) { Text(destination.name) }
                }
                item {
                    if (uiState.albums.isEmpty()) Text("Create an album in Albums first.")
                    else TextButton(onClick = {
                        moveDialog = false
                        onMoveToAlbum(uiState.selectedIds, "")
                    }) { Text("Remove from album") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { moveDialog = false }) { Text("Cancel") } }
    )

    val currentTabScope = when (selectedTab) {
        0 -> SelectionScope.PHOTOS_VIDEOS
        1 -> SelectionScope.DOCUMENTS
        2 -> SelectionScope.SECURE_LINKS
        else -> SelectionScope.NONE
    }
    val isSelectionActive = currentTabScope != SelectionScope.NONE && uiState.selectionScope == currentTabScope
    val currentTabHasItems = when (selectedTab) {
        0 -> visibleMedia.isNotEmpty()
        1 -> uiState.documents.isNotEmpty()
        2 -> uiState.secureLinks.isNotEmpty()
        else -> false
    }

    Scaffold(
        topBar = {
            if (isSelectionActive) {
                val visibleIds = when (currentTabScope) {
                    SelectionScope.PHOTOS_VIDEOS -> visibleMedia.map { it.id }
                    SelectionScope.DOCUMENTS -> uiState.documents.map { it.id }
                    SelectionScope.SECURE_LINKS -> uiState.secureLinks.map { it.id }
                    else -> emptyList()
                }
                VaultSelectionBar(
                    selectedCount = uiState.selectedIds.size,
                    allSelected = visibleIds.isNotEmpty() && uiState.selectedIds.containsAll(visibleIds),
                    onToggleSelectAll = { onSelectAll(currentTabScope, visibleIds) },
                    onDeleteSelected = { showBulkDeleteConfirm = true },
                    onClearSelection = onClearSelection,
                    onAlbum = if (currentTabScope == SelectionScope.PHOTOS_VIDEOS) ({ moveDialog = true }) else null,
                    onSaveToGallery = if (currentTabScope == SelectionScope.PHOTOS_VIDEOS) {
                        { pendingExportAction = "gallery" }
                    } else null,
                    onExportToFiles = if (currentTabScope == SelectionScope.PHOTOS_VIDEOS || currentTabScope == SelectionScope.DOCUMENTS) {
                        { pendingExportAction = "files" }
                    } else null
                )
            } else TopAppBar(
                title = {
                    Text("Media", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                },
                actions = {
                    if (!isSelectionActive && currentTabHasItems && currentTabScope != SelectionScope.NONE) {
                        IconButton(onClick = { onEnterSelectionMode(currentTabScope, null) }) {
                            Icon(Icons.Rounded.SelectAll, "Select")
                        }
                    }
                    androidx.compose.material3.FilledIconButton(
                        onClick = {
                            when (selectedTab) {
                                0 -> { openAlbum = ""; onPickMedia() }
                                1 -> onPickDocument()
                                2 -> onNavigateToSecondary(SecondaryDestination.LinkEditor())
                                3 -> showCreateAlbumDialog = true
                                else -> onPickMedia()
                            }
                        }
                    ) { Icon(Icons.Rounded.Add, listOf("Import media", "Import document", "Add link", "Create album")[selectedTab]) }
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
            androidx.compose.material3.ScrollableTabRow(edgePadding = 0.dp,
                selectedTabIndex = selectedTab,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(14.dp))
            ) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0; openAlbum = ""; onClearSelection() }, text = { Text("Photos/Videos", maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1; onClearSelection() }, text = { Text("Documents", maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 2, onClick = { selectedTab = 2; onClearSelection() }, text = { Text("Secure Links", maxLines = 1, softWrap = false) })
                Tab(selected = selectedTab == 3, onClick = { selectedTab = 3; onClearSelection() }, text = { Text("Albums", maxLines = 1, softWrap = false) })
            }

            if (selectedTab == 0 && album != null) {
                TextButton(onClick = { openAlbum = ""; onClearSelection() }) {
                    Text("All media  /  ${album.name}  ×", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            uiState.bulkProgress?.let { progress ->
                BulkProgressBanner(progress = progress, onCancel = onCancelBulkOperation)
            }



            when (selectedTab) {
                0 -> if (album != null && visibleMedia.isEmpty()) {
                    EmptyMediaState("This album is empty. Select photos in All media, then choose Move to album from More actions.", Icons.Rounded.PhotoLibrary)
                } else PhotosAndVideosSection(
                    mediaList = visibleMedia,
                    isSelectionMode = uiState.selectionScope == SelectionScope.PHOTOS_VIDEOS,
                    selectedIds = uiState.selectedIds,
                    onNavigateToSecondary = onNavigateToSecondary,
                    onEnterSelection = { id -> onEnterSelectionMode(SelectionScope.PHOTOS_VIDEOS, id) },
                    onToggleSelection = { id -> onToggleSelection(SelectionScope.PHOTOS_VIDEOS, id) },
                    onLoadThumbnail = onLoadThumbnail
                )
                1 -> DocumentsSection(
                    documents = uiState.documents,
                    isSelectionMode = uiState.selectionScope == SelectionScope.DOCUMENTS,
                    selectedIds = uiState.selectedIds,
                    onNavigateToSecondary = onNavigateToSecondary,
                    onEnterSelection = { id -> onEnterSelectionMode(SelectionScope.DOCUMENTS, id) },
                    onToggleSelection = { id -> onToggleSelection(SelectionScope.DOCUMENTS, id) },
                    onDeleteDocument = { pendingRemoval = "document" to it }
                )
                2 -> SecureLinksSection(
                    links = uiState.secureLinks,
                    isSelectionMode = uiState.selectionScope == SelectionScope.SECURE_LINKS,
                    selectedIds = uiState.selectedIds,
                    onEnterSelection = { id -> onEnterSelectionMode(SelectionScope.SECURE_LINKS, id) },
                    onToggleSelection = { id -> onToggleSelection(SelectionScope.SECURE_LINKS, id) },
                    onEdit = { onNavigateToSecondary(SecondaryDestination.LinkEditor(it)) },
                    onDeleteLink = { pendingRemoval = "link" to it }
                )
                3 -> AlbumsSection(uiState.albums, { pendingRemoval = "album" to it }) {
                    openAlbum = it
                    selectedTab = 0
                }
            }
        }
    }

    if (showBulkDeleteConfirm) {
        BulkDeleteConfirmDialog(
            count = uiState.selectedIds.size,
            movesToTrash = false,
            onConfirm = {
                showBulkDeleteConfirm = false
                onDeleteSelected(currentTabScope, uiState.selectedIds.toList(), true)
            },
            onDismiss = { showBulkDeleteConfirm = false }
        )
    }

    val activeExportAction = pendingExportAction
    if (activeExportAction != null) {
        val useSafForGallery = activeExportAction == "gallery" && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q
        BulkExportDisclosureDialog(
            actionLabel = if (activeExportAction == "gallery") "Save to Gallery" else "Export to Files",
            count = uiState.selectedIds.size,
            detailNote = if (useSafForGallery) {
                if (uiState.selectedIds.size == 1) "Choose where to save this copy." else "Choose where to save these copies."
            } else null,
            onConfirm = {
                pendingExportAction = null
                if (activeExportAction == "gallery" && !useSafForGallery) {
                    val selectedMedia = uiState.media.filter { uiState.selectedIds.contains(it.id) }
                    onSaveSelectedToGallery(selectedMedia)
                } else {
                    onExportSelectedToFiles(currentTabScope, uiState.selectedIds.toList())
                }
            },
            onDismiss = { pendingExportAction = null }
        )
    }

    if (showCreateAlbumDialog) {
        var albumName by remember { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showCreateAlbumDialog = false },
            title = { Text("Create New Album") },
            text = {
                OutlinedTextField(
                    value = albumName,
                    onValueChange = { albumName = it },
                    label = { Text("Album Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (albumName.isNotBlank()) {
                            onCreateAlbum(albumName.trim())
                            showCreateAlbumDialog = false
                        }
                    }
                ) {
                    Text("Create")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateAlbumDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotosAndVideosSection(
    mediaList: List<MediaRecord>,
    isSelectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onEnterSelection: (String) -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onLoadThumbnail: (suspend (MediaRecord) -> ByteArray?)? = null
) {
    if (mediaList.isEmpty()) {
        EmptyMediaState("No photos or videos encrypted yet. Tap + to import.", Icons.Rounded.PhotoLibrary)
    } else {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(mediaList, key = { it.id }) { item ->
                val thumbBitmap by produceState<ImageBitmap?>(
                    initialValue = null,
                    key1 = item.id,
                    key2 = onLoadThumbnail
                ) {
                    val loader = onLoadThumbnail ?: return@produceState
                    value = withContext(Dispatchers.IO) {
                        val bytes = runCatching { loader(item) }.getOrNull() ?: return@withContext null
                        if (bytes.isEmpty()) return@withContext null
                        try {
                            ensureActive()
                            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                            val maxSide = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
                            val sample = if (maxSide > 320) (maxSide / 240).coerceAtLeast(1) else 1
                            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)?.asImageBitmap()
                            ensureActive()
                            decoded
                        } finally {
                            Arrays.fill(bytes, 0.toByte())
                        }
                    }
                }
                val isSelected = isSelectionMode && selectedIds.contains(item.id)
                OutlinedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(110.dp)
                        .then(
                            if (isSelected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                            else Modifier
                        )
                        .combinedClickable(
                            onClick = {
                                if (isSelectionMode) onToggleSelection(item.id)
                                else onNavigateToSecondary(SecondaryDestination.MediaViewer(item.id))
                            },
                            onLongClick = {
                                if (!isSelectionMode) onEnterSelection(item.id)
                                else onToggleSelection(item.id)
                            }
                        ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val bmp = thumbBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = item.title.ifBlank { item.originalFileName },
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                imageVector = if (item.mediaKind == MediaKind.VIDEO) Icons.Rounded.VideoLibrary else Icons.Rounded.Photo,
                                contentDescription = item.title.ifBlank { item.originalFileName },
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                        if (isSelectionMode) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = if (isSelected) "Selected" else "Not selected",
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(6.dp)
                                    .size(22.dp)
                            )
                        }
                        if (item.mediaKind == MediaKind.VIDEO) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp)
                                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = formatDuration(item.durationMs),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.surface
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DocumentsSection(
    documents: List<DocumentRecord>,
    isSelectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onEnterSelection: (String) -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onDeleteDocument: (String) -> Unit
) {
    if (documents.isEmpty()) {
        EmptyMediaState("No encrypted documents yet. Tap + to import a file.", Icons.Rounded.Description)
    } else {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(documents, key = { it.id }) { doc ->
                val isSelected = isSelectionMode && selectedIds.contains(doc.id)
                OutlinedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (isSelectionMode) onToggleSelection(doc.id)
                                else onNavigateToSecondary(SecondaryDestination.DocumentViewer(doc.id))
                            },
                            onLongClick = {
                                if (!isSelectionMode) onEnterSelection(doc.id)
                                else onToggleSelection(doc.id)
                            }
                        ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (isSelectionMode) {
                            Checkbox(checked = isSelected, onCheckedChange = { onToggleSelection(doc.id) })
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = doc.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val sizeStr = formatFileSize(doc.originalSizeBytes)
                            Text(
                                text = "$sizeStr • ${doc.category}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!isSelectionMode) IconButton(onClick = { onDeleteDocument(doc.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete permanently", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SecureLinksSection(
    links: List<SecureLinkRecord>,
    isSelectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onEnterSelection: (String) -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onEdit: (String) -> Unit = {},
    onDeleteLink: (String) -> Unit
) {
    val context = LocalContext.current

    if (links.isEmpty()) {
        EmptyMediaState("No secure links saved yet. Tap + to save one.", Icons.Rounded.Bookmark)
    } else {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(links, key = { it.id }) { link ->
                val isSelected = isSelectionMode && selectedIds.contains(link.id)
                OutlinedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (isSelectionMode) onToggleSelection(link.id) else onEdit(link.id)
                            },
                            onLongClick = {
                                if (!isSelectionMode) onEnterSelection(link.id)
                                else onToggleSelection(link.id)
                            }
                        ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (isSelectionMode) {
                            Checkbox(checked = isSelected, onCheckedChange = { onToggleSelection(link.id) })
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        val icon = when (link.category) {
                            SecureLinkCategory.MOVIES, SecureLinkCategory.SERIES -> Icons.Rounded.Movie
                            SecureLinkCategory.VIDEOS -> Icons.Rounded.PlayCircle
                            else -> Icons.Rounded.Bookmark
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = link.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = link.url,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!isSelectionMode) IconButton(
                            onClick = {
                                val rawUrl = link.url.trim()
                                val parsed = runCatching { Uri.parse(rawUrl) }.getOrNull()
                                if (parsed != null && isWebLink(rawUrl)) {
                                    runCatching {
                                        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    }.onFailure {
                                        android.widget.Toast.makeText(
                                            context,
                                            "No browser app available to open this link.",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } else {
                                    android.widget.Toast.makeText(
                                        context,
                                        "Only standard http:// or https:// web links can be opened externally.",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.OpenInBrowser, contentDescription = "Open in browser")
                        }
                        if (!isSelectionMode) IconButton(onClick = { onDeleteLink(link.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete permanently", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AlbumsSection(
    albums: List<com.tpeditz.privatevault.v2.data.VaultAlbumRecord>,
    onDeleteAlbum: (String) -> Unit = {},
    onOpen: (String) -> Unit = {}
) {
    if (albums.isEmpty()) {
        EmptyMediaState("No albums created yet. Tap + to create one.", Icons.Rounded.Folder)
    } else {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(albums, key = { it.id }) { album ->
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth().clickable { onOpen(album.id) },
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(14.dp))
                            Text(album.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        IconButton(onClick = { onDeleteAlbum(album.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete Album", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmptyMediaState(message: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return if (mb >= 1.0) {
        "%.1f MB".format(mb)
    } else {
        "%.1f KB".format(kb)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkEditorScreen(
    linkId: String?,
    uiState: VaultUiState,
    onSaveLink: (SecureLinkRecord, (String?) -> Unit) -> Unit,
    onBack: () -> Unit,
    retained: LinkDraft? = null
) {
    val draft = retained ?: remember(linkId) { LinkDraft(uiState.secureLinks.find { it.id == linkId }) }
    androidx.compose.runtime.LaunchedEffect(draft, draft.saved.value) {
        if (draft.saved.value) onBack()
    }
    val existing = draft.original
    var title by draft.title
    var url by draft.url
    var notes by draft.notes
    val category = existing?.category ?: SecureLinkCategory.WEBSITES
    var validate by draft.validate
    var saving by draft.saving
    var error by draft.error
    error?.let { message ->
        androidx.compose.material3.AlertDialog(onDismissRequest = { error = null },
            title = { Text("Couldn’t save") }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } })
    }
    val dirty = title != existing?.title.orEmpty() || url != existing?.url.orEmpty() || notes != existing?.notes.orEmpty()
    fun save() {
        if (saving) return
        validate = true
        if (title.isBlank() || !isWebLink(url)) return
        saving = true
        val base = existing ?: SecureLinkRecord(title = title, url = url)
        onSaveLink(base.copy(title = title, url = url.trim(), category = category, notes = notes), draft::complete)
    }
    val requestBack = EditorGuard(dirty, saving, onBack) { save() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (linkId == null) "Save Link" else "Edit Link") },
                navigationIcon = {
                    IconButton(onClick = requestBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("Title") },
                isError = validate && title.isBlank(),
                supportingText = if (validate && title.isBlank()) { { Text("Enter a title.") } } else null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("URL") },
                isError = validate && !isWebLink(url),
                supportingText = if (validate && !isWebLink(url)) {
                    { Text("Enter an HTTP or HTTPS address with a host, such as https://example.com.") }
                } else null,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text("Notes") },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = { save() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Save Link")
            }
        }
    }
}

internal fun isWebLink(input: String): Boolean = runCatching {
    val uri = java.net.URI(input.trim())
    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && uri.port in -1..65535
}.getOrDefault(false)
