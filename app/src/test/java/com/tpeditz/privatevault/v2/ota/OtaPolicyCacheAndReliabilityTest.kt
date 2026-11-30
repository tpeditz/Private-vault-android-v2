package com.tpeditz.privatevault.v2.ota

import com.tpeditz.privatevault.v2.policy.AllowlistedFeatureFlags
import com.tpeditz.privatevault.v2.policy.ClientPolicyStateRecord
import com.tpeditz.privatevault.v2.policy.PolicyCacheStore
import com.tpeditz.privatevault.v2.policy.TrustedControlPolicySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OtaPolicyCacheAndReliabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pendingStoreClearPreservesSharedDirectoryPolicyCache() {
        val sharedDir = tempFolder.newFolder("ota_updates")
        val cacheFile = File(sharedDir, "control-policy-cache.json")
        val cacheStore = PolicyCacheStore(cacheFile)

        val now = System.currentTimeMillis()
        val snapshot = TrustedControlPolicySnapshot(
            schemaVersion = TrustedControlPolicySnapshot.CURRENT_SCHEMA_VERSION,
            fetchedAtEpochMs = now,
            sourceOrigin = "https://example.supabase.co",
            policyState = ClientPolicyStateRecord(
                singleton = true,
                revision = 5L,
                updatedAtEpochMs = now
            ),
            releases = emptyList(),
            announcements = emptyList(),
            featureFlags = AllowlistedFeatureFlags(
                betaEnrollmentEnabled = false,
                feedbackEnabled = false,
                onlineMaintenance = false,
                updateCheckIntervalHours = 24
            )
        )
        cacheStore.writeSnapshot(snapshot)
        assertTrue(cacheFile.exists())

        val pendingStore = PendingOtaDownloadStore(sharedDir)
        val apkFile = pendingStore.apkFile(8)
        apkFile.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        pendingStore.save(
            UpdateManifest(
                schemaVersion = 1,
                applicationId = "com.tpeditz.privatevault.v2",
                versionCode = 8,
                versionName = "2.2.0",
                apkUrl = "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.2.0/private-vault.apk",
                sha256 = "0".repeat(64),
                sizeBytes = 4L,
                publishedAt = "2026-11-30T00:00:00Z",
                releaseNotes = "Test",
                signingCertSha256 = "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
            )
        )
        assertTrue(File(sharedDir, "pending-update.json").exists())

        // Clearing pending download artifacts must NEVER wipe control-policy-cache.json.
        pendingStore.clear()

        assertFalse(apkFile.exists())
        assertFalse(File(sharedDir, "pending-update.json").exists())
        assertTrue(cacheFile.exists())
        val reloaded = cacheStore.readSnapshot()
        assertNotNull(reloaded)
        assertEquals(24, reloaded!!.featureFlags.updateCheckIntervalHours)
        assertEquals(5L, reloaded.policyState.revision)
    }
}
