package com.tpeditz.privatevault.v2.ui

import com.tpeditz.privatevault.v2.data.ChecklistEntry
import com.tpeditz.privatevault.v2.ui.screens.isWebLink
import org.junit.Assert.*
import org.junit.Test

class EditorDraftTest {
    @Test fun onlyHostedHttpLinksAreAccepted() {
        listOf("https://example.org", " HTTP://localhost:8080/a?q=x#y ", "https://[::1]/").forEach {
            assertTrue(isWebLink(it))
        }
        listOf("", "file:///tmp/demo", "http://", "https:///nohost", "example.org",
            "https://host:65536", "https://a b", "https:relative", "mailto:test@example.org").forEach {
            assertFalse(isWebLink(it))
        }
    }

    @Test fun draftsAreSessionSlotAndDestinationBound() {
        val store = EditorDraftStore()
        val state = VaultUiState(isUnlocked = true, activeSlotId = 0)
        val route = SecondaryDestination.PasswordEditor()
        fun login(sid: Long = 1, slot: Int = 0) = store.open(sid, slot, route, state) as LoginDraft
        val initial = login()
        initial.password.value = "example"
        assertSame(initial, login())
        initial.complete("Retry")
        assertTrue(login().password.value.isNotEmpty())
        assertEquals("Retry", login().error.value)
        assertTrue(login(2).password.value.isEmpty())
        login(2).password.value = "example"
        assertTrue(login(2, 1).password.value.isEmpty())
        val other = store.open(2, 1, SecondaryDestination.PasswordEditor("other"), state)
        assertNotSame(other, login(2, 1))
        val note = SecondaryDestination.NoteEditor()
        val draft = store.open(2, 1, note, state) as NoteDraft
        draft.pending.value = "Pending"
        draft.checklist.add(ChecklistEntry(text = "Done", isChecked = true))
        val again = store.open(2, 1, note, state) as NoteDraft
        assertEquals(draft.id, again.id)
        assertTrue(again.checklist.single().isChecked)
        assertEquals("Pending", again.pending.value)
        val link = SecondaryDestination.LinkEditor()
        val before = store.open(2, 1, link, state) as LinkDraft
        before.url.value = "https://example.org"
        assertSame(before, store.open(2, 1, link, state))
        store.clear()
        assertTrue((store.open(2, 1, link, state) as LinkDraft).url.value.isEmpty())
    }
}
