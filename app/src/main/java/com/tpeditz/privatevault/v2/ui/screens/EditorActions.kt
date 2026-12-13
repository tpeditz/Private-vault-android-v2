package com.tpeditz.privatevault.v2.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.material3.*
import androidx.compose.runtime.*

internal fun emptyFilterText(filter: String, folder: String?, kind: String): String = when {
    folder != null -> "No matching $kind in this folder"
    filter == "Trash" -> "Trash is empty"
    filter == "Archived" -> "No archived $kind"
    filter == "Favorites" -> "No favorite $kind"
    else -> "No $kind yet. Tap + to add one."
}

@Composable
internal fun ConfirmAction(title: String, message: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = { dismiss(); confirm() }) { Text(action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

@Composable
internal fun EditorGuard(dirty: Boolean, saving: Boolean, back: () -> Unit, save: () -> Unit): () -> Unit {
    var ask by remember { mutableStateOf(false) }
    val requestBack: () -> Unit = {
        if (!saving) {
            if (dirty) ask = true else back()
        }
    }
    BackHandler(onBack = requestBack)
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("Save changes?") },
        text = { Text("Leaving without saving will discard your changes.") },
        confirmButton = { TextButton(onClick = { ask = false; save() }) { Text("Save") } },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                TextButton(onClick = { ask = false; back() }) { Text("Discard") }
                TextButton(onClick = { ask = false }) { Text("Cancel") }
            }
        }
    )
    if (saving) androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
        CircularProgressIndicator()
    }
    return requestBack
}
