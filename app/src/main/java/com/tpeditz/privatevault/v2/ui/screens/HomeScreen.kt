package com.tpeditz.privatevault.v2.ui.screens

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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tpeditz.privatevault.v2.data.CredentialRecord
import com.tpeditz.privatevault.v2.data.NoteRecord
import com.tpeditz.privatevault.v2.data.SecureLinkRecord
import com.tpeditz.privatevault.v2.data.VaultItem
import com.tpeditz.privatevault.v2.ui.PrimaryTab
import com.tpeditz.privatevault.v2.ui.SecondaryDestination
import com.tpeditz.privatevault.v2.ui.VaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    uiState: VaultUiState,
    onNavigateToTab: (PrimaryTab) -> Unit,
    onNavigateToSecondary: (SecondaryDestination) -> Unit,
    onLockVault: () -> Unit,
    onDismissAnnouncement: (com.tpeditz.privatevault.v2.policy.AnnouncementRecord) -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Private Vault",
                        maxLines = 1,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            actions = {
                IconButton(onClick = onLockVault) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = "Lock Vault",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background
            )
        )

        var searchQuery by remember { mutableStateOf("") }
        var debouncedQuery by remember { mutableStateOf("") }
        LaunchedEffect(searchQuery) {
            if (searchQuery.isBlank()) {
                debouncedQuery = ""
            } else {
                delay(150L)
                debouncedQuery = searchQuery.trim()
            }
        }

        VaultSearch(searchQuery, "Search your vault") { searchQuery = it }

        if (debouncedQuery.isNotBlank()) {
            val q = debouncedQuery
            val matchedNotes = remember(q, uiState.notes) {
                uiState.notes.filter { !it.isTrashed && (it.title.contains(q, true) || it.body.contains(q, true) || it.checklistItems.any { entry -> entry.text.contains(q, true) } || it.tags.any { tag -> tag.contains(q, true) }) }
            }
            val matchedPasswords = remember(q, uiState.credentials) {
                uiState.credentials.filter {
                    !it.isTrashed && (it.serviceName.contains(q, true) || it.username.contains(q, true) || it.websiteUrl.contains(q, true) || it.accountLabel.contains(q, true))
                }
            }
            val matchedMedia = remember(q, uiState.media) {
                uiState.media.filter { !it.isTrashed && (it.title.contains(q, true) || it.originalFileName.contains(q, true)) }
            }
            val matchedDocs = remember(q, uiState.documents) {
                uiState.documents.filter { !it.isTrashed && (it.title.contains(q, true) || it.originalFileName.contains(q, true)) }
            }
            val matchedLinks = remember(q, uiState.secureLinks) {
                uiState.secureLinks.filter { !it.isTrashed && (it.title.contains(q, true) || it.url.contains(q, true)) }
            }

            val totalMatches = matchedNotes.size + matchedPasswords.size + matchedMedia.size + matchedDocs.size + matchedLinks.size

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Text(
                        text = when (totalMatches) {
                            0 -> "No results for \"$q\""
                            1 -> "1 result for \"$q\""
                            else -> "$totalMatches results for \"$q\""
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (matchedNotes.isNotEmpty()) {
                    item { Text("Notes (${matchedNotes.size})", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                    items(matchedNotes, key = { "note_${it.id}" }) { note ->
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().clickable { onNavigateToSecondary(SecondaryDestination.NoteEditor(note.id)) },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(note.title.ifBlank { "Untitled Note" }, fontWeight = FontWeight.SemiBold)
                                    if (note.body.isNotBlank()) {
                                        Text(note.body.take(60), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }

                if (matchedPasswords.isNotEmpty()) {
                    item { Text("Logins (${matchedPasswords.size})", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                    items(matchedPasswords, key = { "cred_${it.id}" }) { cred ->
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().clickable { onNavigateToSecondary(SecondaryDestination.PasswordEditor(cred.id)) },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(cred.serviceName, fontWeight = FontWeight.SemiBold)
                                    Text(cred.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }

                if (matchedMedia.isNotEmpty()) {
                    item { Text("Media (${matchedMedia.size})", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                    items(matchedMedia, key = { "media_${it.id}" }) { med ->
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().clickable { onNavigateToSecondary(SecondaryDestination.MediaViewer(med.id)) },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(med.originalFileName, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                if (matchedDocs.isNotEmpty()) {
                    item { Text("Documents (${matchedDocs.size})", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                    items(matchedDocs, key = { "doc_${it.id}" }) { doc ->
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().clickable { onNavigateToSecondary(SecondaryDestination.DocumentViewer(doc.id)) },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(doc.originalFileName, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                if (matchedLinks.isNotEmpty()) {
                    item { Text("Secure Links (${matchedLinks.size})", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                    items(matchedLinks, key = { "link_${it.id}" }) { link ->
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().clickable { onNavigateToSecondary(SecondaryDestination.LinkEditor(link.id)) },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(link.title, fontWeight = FontWeight.SemiBold)
                                    Text(link.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (uiState.onlineMaintenanceActive) {
                item {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                "Online services are in maintenance. Your local offline vault works normally.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            if (uiState.activeAnnouncements.isNotEmpty()) {
                items(uiState.activeAnnouncements, key = { "ann_${it.id}" }) { ann ->
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    ann.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { onDismissAnnouncement(ann) },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Dismiss announcement",
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                            Text(ann.message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            // Privacy Summary Card (One tap to open Privacy Dashboard)
            item {
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onNavigateToSecondary(SecondaryDestination.PrivacyDashboard) },
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Security,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(
                                        text = "Vault Protection",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${uiState.privacyMetrics.totalItemsCount} items stored safely",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = "Audit",
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // Password Health Progress
                        val healthScore = uiState.privacyMetrics.averagePasswordScore
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Password Health: $healthScore / 100",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            if (uiState.privacyMetrics.weakPasswordsCount > 0) {
                                Text(
                                    text = "${uiState.privacyMetrics.weakPasswordsCount} weak",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { (healthScore.toFloat() / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        val lastBackupText = if (uiState.privacyMetrics.lastLocalBackupEpochMs > 0) {
                            val df = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
                            val metrics = uiState.privacyMetrics
                            val label = when (metrics.lastLocalBackupEpochMs) {
                                metrics.lastFullLocalMs -> "Full backup"
                                metrics.lastPartialLocalMs -> "Partial backup"
                                else -> "Backup (scope unknown)"
                            }
                            "$label · " + df.format(Date(metrics.lastLocalBackupEpochMs))
                        } else {
                            "No local backup created yet"
                        }
                        Text(
                            text = lastBackupText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Quick Actions Section
            item {
                if (uiState.privacyMetrics.totalItemsCount == 0) {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Getting Started",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Everything inside Private Vault stays encrypted on your device. Tap a quick action below to save your first note, password, photo, document, or encrypted backup.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                }
                Text(
                    text = "Quick Actions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickActionCard(
                        title = "New Note",
                        icon = Icons.Rounded.Description,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToSecondary(SecondaryDestination.NoteEditor()) }
                    )
                    QuickActionCard(
                        title = "New Password",
                        icon = Icons.Rounded.Key,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToSecondary(SecondaryDestination.PasswordEditor()) }
                    )
                    QuickActionCard(
                        title = "Generate",
                        icon = Icons.Rounded.Refresh,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToSecondary(SecondaryDestination.Tools) }
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickActionCard(
                        title = "Media",
                        icon = Icons.Rounded.PhotoLibrary,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToTab(PrimaryTab.MEDIA) }
                    )
                    QuickActionCard(
                        title = "Save Link",
                        icon = Icons.Rounded.Bookmark,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToSecondary(SecondaryDestination.LinkEditor()) }
                    )
                    QuickActionCard(
                        title = "Back Up",
                        icon = Icons.Rounded.SaveAlt,
                        modifier = Modifier.weight(1f),
                        onClick = { onNavigateToSecondary(SecondaryDestination.BackupAndRestore) }
                    )
                }
            }

            // Tools & Authenticator Shortcuts
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedCard(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onNavigateToSecondary(SecondaryDestination.Authenticator) },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Timer,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Authenticator",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "${uiState.authenticators.size} codes",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    OutlinedCard(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onNavigateToSecondary(SecondaryDestination.Tools) },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Password Tools",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Audit & Generator",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Recent / Favorites Section (Titles only, no secrets exposed)
            val favoriteItems = (uiState.notes.filter { it.isFavorite && !it.isTrashed } +
                uiState.credentials.filter { it.isFavorite && !it.isTrashed } +
                uiState.secureLinks.filter { it.isFavorite && !it.isTrashed }).take(5)

            if (favoriteItems.isNotEmpty()) {
                item {
                    Text(
                        text = "Favorites",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                items(favoriteItems, key = { it.id }) { item ->
                    OutlinedCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                when (item) {
                                    is NoteRecord -> onNavigateToSecondary(SecondaryDestination.NoteEditor(item.id))
                                    is CredentialRecord -> onNavigateToSecondary(SecondaryDestination.PasswordEditor(item.id))
                                    is SecureLinkRecord -> onNavigateToSecondary(SecondaryDestination.LinkEditor(item.id))
                                    else -> {}
                                }
                            },
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon = when (item) {
                                is NoteRecord -> Icons.Rounded.Description
                                is CredentialRecord -> Icons.Rounded.Key
                                is SecureLinkRecord -> Icons.Rounded.Bookmark
                                else -> Icons.Rounded.Folder
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            val title = when (item) {
                                is NoteRecord -> item.title.ifBlank { "Untitled Note" }
                                is CredentialRecord -> item.serviceName.ifBlank { "Credential" }
                                is SecureLinkRecord -> item.title.ifBlank { "Link" }
                                else -> "Item"
                            }
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
}

@Composable
fun QuickActionCard(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    ElevatedCard(
        modifier = modifier.clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
