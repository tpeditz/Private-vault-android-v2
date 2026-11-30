package com.tpeditz.privatevault.v2.ui

import com.tpeditz.privatevault.v2.data.NoteRecord
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates overlapping explicit note saves and rapid checklist toggles per note ID
 * so intermediate saves never drop the latest checkbox state.
 */
internal class ChecklistSaveCoordinator(
    private val persistNote: suspend (note: NoteRecord, expectedSessionId: Long) -> Unit,
    private val isSessionValid: (expectedSessionId: Long) -> Boolean
) {
    private val noteMutexes = ConcurrentHashMap<String, Mutex>()
    private val pendingCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val latestNotes = ConcurrentHashMap<String, NoteRecord>()

    suspend fun saveExplicitNote(note: NoteRecord, expectedSessionId: Long): NoteRecord {
        val mutex = noteMutexes.computeIfAbsent(note.id) { Mutex() }
        return mutex.withLock {
            latestNotes.remove(note.id)
            val recordToSave = note.copy(updatedAtEpochMs = System.currentTimeMillis())
            persistNote(recordToSave, expectedSessionId)
            recordToSave
        }
    }

    fun stageChecklistToggle(note: NoteRecord) {
        latestNotes[note.id] = note
        pendingCounts.computeIfAbsent(note.id) { AtomicInteger(0) }.incrementAndGet()
    }

    suspend fun flushStagedChecklistToggle(noteId: String, expectedSessionId: Long): Boolean {
        val mutex = noteMutexes.computeIfAbsent(noteId) { Mutex() }
        val counter = pendingCounts.computeIfAbsent(noteId) { AtomicInteger(0) }
        try {
            return mutex.withLock {
                if (!isSessionValid(expectedSessionId)) return@withLock false
                val latestSnapshot = latestNotes[noteId] ?: return@withLock false
                persistNote(latestSnapshot, expectedSessionId)
                if (latestNotes[noteId] === latestSnapshot) {
                    latestNotes.remove(noteId, latestSnapshot)
                }
                true
            }
        } catch (e: Throwable) {
            latestNotes.remove(noteId)
            throw e
        } finally {
            if (counter.decrementAndGet() <= 0) {
                counter.set(0)
            }
        }
    }

    fun hasPendingToggles(noteId: String): Boolean =
        (pendingCounts[noteId]?.get() ?: 0) > 0

    fun clearSessionState() {
        latestNotes.clear()
        pendingCounts.clear()
        noteMutexes.clear()
    }
}
