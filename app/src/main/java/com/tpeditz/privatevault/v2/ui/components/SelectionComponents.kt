package com.tpeditz.privatevault.v2.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Deselect
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tpeditz.privatevault.v2.ui.BulkProgressState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultSelectionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleSelectAll: () -> Unit,
    onDeleteSelected: () -> Unit,
    onClearSelection: () -> Unit,
    onRestore: (() -> Unit)? = null,
    onAlbum: (() -> Unit)? = null,
    onSaveToGallery: (() -> Unit)? = null,
    onExportToFiles: (() -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    val enabled = selectedCount > 0
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        navigationIcon = {
            IconButton(onClick = onClearSelection) {
                Icon(Icons.Rounded.Close, "Exit selection mode")
            }
        },
        title = {
            Text(if (enabled) "$selectedCount selected" else "Select items", style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        },
        actions = {
            IconToggleButton(checked = allSelected, onCheckedChange = { onToggleSelectAll() }) {
                Icon(if (allSelected) Icons.Rounded.Deselect else Icons.Rounded.SelectAll, if (allSelected) "Deselect all" else "Select all")
            }
            if (onRestore != null) {
                IconButton(onClick = onRestore, enabled = enabled) {
                    Icon(Icons.Rounded.RestoreFromTrash, "Restore selected")
                }
            }
            IconButton(onClick = onDeleteSelected, enabled = enabled) {
                Icon(Icons.Rounded.Delete, "Delete selected",
                    tint = if (enabled) MaterialTheme.colorScheme.error else LocalContentColor.current)
            }
            if (onExportToFiles != null || onSaveToGallery != null || onAlbum != null) {
                androidx.compose.foundation.layout.Box {
                    IconButton(onClick = { expanded = true }, enabled = enabled) {
                        Icon(Icons.Rounded.MoreVert, "More actions")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        if (onAlbum != null) DropdownMenuItem(text = { Text("Move to album") },
                            onClick = { expanded = false; onAlbum() })
                        if (onSaveToGallery != null) DropdownMenuItem(text = { Text("Save to Gallery") },
                            onClick = { expanded = false; onSaveToGallery() })
                        if (onExportToFiles != null) DropdownMenuItem(text = { Text("Export to Files") },
                            onClick = { expanded = false; onExportToFiles() })
                    }
                }
            }
        }
    )
}

@Composable
fun BulkProgressBanner(
    progress: BulkProgressState,
    onCancel: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${progress.title} (${progress.current}/${progress.total})",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onCancel) {
                    Text("Cancel")
                }
            }
            val ratio = if (progress.total > 0) {
                (progress.current.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
            } else 0f
            LinearProgressIndicator(
                progress = { ratio },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
            )
        }
    }
}

@Composable
fun BulkDeleteConfirmDialog(
    count: Int,
    movesToTrash: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val items = if (count == 1) "1 item" else "$count items"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (movesToTrash) "Move $items to Trash?" else "Permanently delete $items?") },
        text = {
            Text(if (movesToTrash) "You can restore your selection from Trash."
                else "The selected items and their vault files will be deleted permanently. This cannot be undone.")
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text(if (movesToTrash) "Move to Trash" else "Delete Permanently")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun BulkExportDisclosureDialog(
    actionLabel: String,
    count: Int,
    detailNote: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val baseMessage = "Exported copies are unencrypted and can be viewed by other apps outside Private Vault. " +
        "Your encrypted originals remain safely inside the vault."
    val fullMessage = if (detailNote.isNullOrBlank()) baseMessage else "$baseMessage\n\n$detailNote"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$actionLabel ($count ${if (count == 1) "item" else "items"})") },
        text = { Text(fullMessage) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("Continue")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
