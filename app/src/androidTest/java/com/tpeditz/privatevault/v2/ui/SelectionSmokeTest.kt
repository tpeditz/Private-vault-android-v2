package com.tpeditz.privatevault.v2.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.ui.screens.PasswordsScreen
import com.tpeditz.privatevault.v2.ui.theme.PrivateVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SelectionSmokeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectAndRestore() {
        val active = CredentialRecord(serviceName = "Example", username = "user", password = "sample")
        val deleted = active.copy(id = "deleted", serviceName = "Deleted", isTrashed = true)
        var state by mutableStateOf(VaultUiState(credentials = listOf(active, deleted)))
        var restored = ""
        compose.setContent {
            PrivateVaultTheme {
                PasswordsScreen(uiState = state, onNavigateToSecondary = {}, onSaveCredential = {},
                    onDeleteCredential = { _, _ -> }, onRestoreCredential = { restored = it },
                    onCopyPassword = { _, _ -> }, onSearchChange = {}, onPickCsvFile = {},
                    onEnterSelectionMode = { scope, _ -> state = state.copy(selectionScope = scope) },
                    onSelectAll = { _, ids -> state = state.copy(selectedIds = ids.toSet()) },
                    onClearSelection = { state = state.copy(selectionScope = SelectionScope.NONE, selectedIds = emptySet()) })
            }
        }
        compose.onNodeWithContentDescription("Copy password").assertIsDisplayed()
        compose.onNodeWithContentDescription("Select").performClick()
        compose.onNodeWithContentDescription("Select all").performClick()
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.onNodeWithContentDescription("New Password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Exit selection mode").performClick()
        compose.onNodeWithText("Trash").performScrollTo().performClick()
        compose.onNodeWithText("Restore").performClick()
        compose.runOnIdle { assertEquals(deleted.id, restored) }
    }
}
