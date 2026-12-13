package com.tpeditz.privatevault.v2.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tpeditz.privatevault.v2.data.*
import com.tpeditz.privatevault.v2.ui.screens.MediaScreen
import com.tpeditz.privatevault.v2.ui.screens.PrivacyDashboardScreen
import com.tpeditz.privatevault.v2.ui.screens.PasswordsScreen
import com.tpeditz.privatevault.v2.ui.theme.PrivateVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class SelectionAndEditorTest {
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
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Authenticator").assertIsDisplayed()
        compose.onNodeWithText("Import CSV").assertIsDisplayed().performClick()
        compose.onNodeWithText("Logins").assertIsDisplayed()
        compose.onNodeWithContentDescription("Select").performClick()
        compose.onNodeWithContentDescription("Select all").performClick()
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.onNodeWithContentDescription("New Password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete selected").performClick()
        compose.onNodeWithText("Move 1 item to Trash?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Exit selection mode").performClick()
        compose.onNodeWithText("Trash").performScrollTo().performClick()
        compose.onNodeWithText("Restore").performClick()
        compose.runOnIdle { assertEquals(deleted.id, restored) }
    }

    @Test fun failedSavePreservesDraftAndBackAsksBeforeDiscarding() {
        var exits = 0
        val cred = CredentialRecord(serviceName = "Demo", username = "alice", password = "sample")
        compose.setContent {
            PrivateVaultTheme {
                com.tpeditz.privatevault.v2.ui.screens.PasswordEditorScreen(
                    credentialId = cred.id, uiState = VaultUiState(credentials = listOf(cred)),
                    onSaveCredential = { _, done -> done("Try again") },
                    onDeleteCredential = {}, onCopyPassword = { _, _ -> },
                    onRestorePassword = { _, _ -> }, onBack = { exits++ })
            }
        }
        compose.onNodeWithText("Demo").performTextReplacement("Edited")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText("Edited").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.runOnIdle { assertEquals(1, exits) }
    }

    @Test fun albumMoveAndLinkDeletionRequireExplicitActions() {
        val item = MediaRecord(title = "Example", originalFileName = "image.jpg", mimeType = "image/jpeg",
            mediaKind = MediaKind.PHOTO, originalSizeBytes = 0, encryptedSizeBytes = 0, chunkCount = 0,
            fileMediaKeyBase64 = "", thumbnailKeyBase64 = "", ciphertextSha256Hex = "")
        val album = VaultAlbumRecord(name = "Sample album")
        val link = SecureLinkRecord(title = "Example", url = "https://example.org")
        var moved = ""
        var deleted = ""
        var state by mutableStateOf(VaultUiState(media = listOf(item), albums = listOf(album),
            secureLinks = listOf(link), selectionScope = SelectionScope.PHOTOS_VIDEOS, selectedIds = setOf(item.id)))
        compose.setContent {
            PrivateVaultTheme {
                MediaScreen(state, {}, {}, {}, {}, {}, { deleted = it }, onMoveToAlbum = { ids, target ->
                    assertEquals(setOf(item.id), ids)
                    moved = target
                    state = state.copy(selectionScope = SelectionScope.NONE, selectedIds = emptySet())
                })
            }
        }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Move to album").performClick()
        compose.onNodeWithText("Sample album").performClick()
        compose.runOnIdle { assertEquals(album.id, moved) }
        compose.onNodeWithText("Secure Links").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Delete permanently").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals("", deleted) }
        compose.onNodeWithContentDescription("Delete permanently").performClick()
        compose.onNodeWithText("Delete permanently").performClick()
        compose.runOnIdle { assertEquals(link.id, deleted) }
    }

    @Test fun dashboardSeparatesPartialAndFullBackups() {
        compose.setContent {
            PrivateVaultTheme {
                PrivacyDashboardScreen(VaultUiState(privacyMetrics = PrivacyHealthMetrics(
                    lastFullLocalMs = 0, lastPartialLocalMs = 1700000000000)), {}, {}, {})
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Partial local backup"))
        compose.onNodeWithText("Full local backup").assertExists()
        compose.onNodeWithText("Partial local backup").assertExists()
        compose.onNodeWithText("No confirmed date").assertExists()
    }
}
