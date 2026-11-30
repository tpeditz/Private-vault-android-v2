package com.tpeditz.privatevault.v2

import android.app.Application
import com.tpeditz.privatevault.v2.data.AppPreferencesRepository
import com.tpeditz.privatevault.v2.data.PrivateVaultDatabase
import com.tpeditz.privatevault.v2.data.VaultRepository
import com.tpeditz.privatevault.v2.ota.OtaUpdateManager
import com.tpeditz.privatevault.v2.policy.OtaPolicyScheduler
import com.tpeditz.privatevault.v2.policy.PolicyCacheStore
import com.tpeditz.privatevault.v2.policy.SupabaseOtaPolicyGate
import com.tpeditz.privatevault.v2.policy.SupabasePolicyClient
import com.tpeditz.privatevault.v2.security.SensitiveClipboardManager
import com.tpeditz.privatevault.v2.security.VaultSessionManager
import com.tpeditz.privatevault.v2.sync.GoogleDriveSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application container for PRIVATE VAULT V2.
 * Maintains central, thread-safe instances of database, repository, session authority,
 * preferences, and system service managers.
 */
class PrivateVaultApplication : Application() {

    lateinit var database: PrivateVaultDatabase
        private set

    lateinit var sessionManager: VaultSessionManager
        private set

    lateinit var preferencesRepository: AppPreferencesRepository
        private set

    lateinit var clipboardManager: SensitiveClipboardManager
        private set

    lateinit var repository: VaultRepository
        private set

    lateinit var otaUpdateManager: OtaUpdateManager
        private set

    lateinit var googleDriveSyncManager: GoogleDriveSyncManager
        private set

    lateinit var policyCacheStore: PolicyCacheStore
        private set

    lateinit var supabasePolicyClient: SupabasePolicyClient
        private set

    lateinit var otaPolicyGate: SupabaseOtaPolicyGate
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        sessionManager = VaultSessionManager()
        database = PrivateVaultDatabase.getInstance(this)
        preferencesRepository = AppPreferencesRepository(this)
        clipboardManager = SensitiveClipboardManager(this)

        repository = VaultRepository(
            context = this,
            dao = database.vaultDao(),
            sessionManager = sessionManager,
            preferencesRepository = preferencesRepository
        )

        policyCacheStore = PolicyCacheStore(File(File(filesDir, "ota_updates"), "control-policy-cache.json"))
        supabasePolicyClient = SupabasePolicyClient()
        otaPolicyGate = SupabaseOtaPolicyGate(
            preferencesRepository = preferencesRepository,
            policyClient = supabasePolicyClient,
            cacheStore = policyCacheStore,
            installedVersionCodeProvider = { OtaUpdateManager.getInstalledVersionCode(this) }
        )
        otaUpdateManager = OtaUpdateManager(
            context = this,
            policyGate = otaPolicyGate
        )
        googleDriveSyncManager = GoogleDriveSyncManager()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val autoEnabled = runCatching { preferencesRepository.automaticOtaCheckEnabled.first() }.getOrDefault(true)
            if (autoEnabled) {
                val interval = runCatching { preferencesRepository.effectiveOtaCheckIntervalHours.first() }
                    .getOrDefault(com.tpeditz.privatevault.v2.policy.AllowlistedFeatureFlags.DEFAULT_UPDATE_CHECK_INTERVAL_HOURS)
                OtaPolicyScheduler.schedulePeriodicPolicyCheck(this@PrivateVaultApplication, interval)
            } else {
                OtaPolicyScheduler.cancelPeriodicPolicyCheck(this@PrivateVaultApplication)
            }
        }
    }

    companion object {
        lateinit var instance: PrivateVaultApplication
            private set
    }
}
