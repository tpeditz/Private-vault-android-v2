package com.tpeditz.privatevault.v2.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import com.tpeditz.privatevault.v2.data.*

/** One editor per unlocked session. These objects are never serialized or put in saved state. */
internal sealed class EditorDraft {
    val saving = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val saved = mutableStateOf(false)

    fun complete(message: String?) {
        saving.value = false
        error.value = message
        saved.value = message == null
    }
}

internal class NoteDraft(val original: NoteRecord?) : EditorDraft() {
    val id = original?.id ?: java.util.UUID.randomUUID().toString()
    val createdAt = original?.createdAtEpochMs ?: System.currentTimeMillis()
    val title = mutableStateOf(original?.title.orEmpty())
    val body = mutableStateOf(original?.body.orEmpty())
    val format = mutableStateOf(original?.format ?: NoteBodyFormat.PLAIN_TEXT)
    val pinned = mutableStateOf(original?.isPinned ?: false)
    val favorite = mutableStateOf(original?.isFavorite ?: false)
    val archived = mutableStateOf(original?.isArchived ?: false)
    val checklist = mutableStateListOf<ChecklistEntry>().apply { addAll(original?.checklistItems.orEmpty()) }
    val pending = mutableStateOf("")
}

internal class LoginDraft(val original: CredentialRecord?) : EditorDraft() {
    val serviceName = mutableStateOf(original?.serviceName.orEmpty())
    val accountLabel = mutableStateOf(original?.accountLabel.orEmpty())
    val username = mutableStateOf(original?.username.orEmpty())
    val password = mutableStateOf(original?.password.orEmpty())
    val websiteUrl = mutableStateOf(original?.websiteUrl.orEmpty())
    val notes = mutableStateOf(original?.notes.orEmpty())
    val isFavorite = mutableStateOf(original?.isFavorite ?: false)
    val isPinned = mutableStateOf(original?.isPinned ?: false)
    val archived = mutableStateOf(original?.isArchived ?: false)
    val folderId = mutableStateOf(original?.folderId ?: VaultFolder.DEFAULT_CREDENTIAL_FOLDER_ID)
}

internal class LinkDraft(val original: SecureLinkRecord?) : EditorDraft() {
    val title = mutableStateOf(original?.title.orEmpty())
    val url = mutableStateOf(original?.url.orEmpty())
    val notes = mutableStateOf(original?.notes.orEmpty())
    val validate = mutableStateOf(false)
}

internal class EditorDraftStore {
    private var key: Triple<Long, Int, SecondaryDestination>? = null
    private var draft: EditorDraft? = null

    fun clear() {
        key = null
        draft = null
    }

    fun open(session: Long, slot: Int, route: SecondaryDestination, state: VaultUiState): EditorDraft? {
        val next = Triple(session, slot, route)
        if (next != key) {
            clear()
            draft = when (route) {
                is SecondaryDestination.NoteEditor -> NoteDraft(state.notes.find { it.id == route.noteId })
                is SecondaryDestination.PasswordEditor -> LoginDraft(state.credentials.find { it.id == route.credentialId })
                is SecondaryDestination.LinkEditor -> LinkDraft(state.secureLinks.find { it.id == route.linkId })
                else -> null
            }
            key = next
        }
        return draft
    }
}
