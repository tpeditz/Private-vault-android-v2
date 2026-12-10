package com.tpeditz.privatevault.v2.ota

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.android.apksig.ApkVerifier
import com.tpeditz.privatevault.v2.BuildConfig
import com.tpeditz.privatevault.v2.policy.InstallAuthorizationDecision
import com.tpeditz.privatevault.v2.policy.OtaCheckPolicyResolution
import com.tpeditz.privatevault.v2.policy.OtaPolicyGate
import com.tpeditz.privatevault.v2.policy.PolicyFormatters
import com.tpeditz.privatevault.v2.policy.PolicySyncResult
import com.tpeditz.privatevault.v2.policy.ReleaseChannel
import com.tpeditz.privatevault.v2.policy.ReleasePriority
import com.tpeditz.privatevault.v2.policy.TrustedControlPolicySnapshot
import com.tpeditz.privatevault.v2.policy.UNABLE_PAUSED_MESSAGE
import com.tpeditz.privatevault.v2.policy.UNABLE_TO_VERIFY_UPDATE_MESSAGE
import com.tpeditz.privatevault.v2.security.SafeVaultLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Self-contained HTTPS OTA Update Manager for PRIVATE VAULT V2.
 * Connects to single official GitHub repository: tpeditz/Private-vault-android-v2.
 */
class OtaUpdateManager(
    private val context: Context?,
    private val installedSignerDigestsProvider: () -> Set<String> = {
        context?.let { getInstalledSignerSha256Digests(it) } ?: emptySet()
    },
    private val installedVersionCodeProvider: () -> Long = {
        context?.let { getInstalledVersionCode(it) } ?: 1L
    },
    private val archiveInfoParser: (Context?, File) -> PackageInfo? = { ctx, apkFile ->
        ctx?.packageManager?.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.GET_META_DATA
        )
    },
    // Keep the verified candidate in private files, not evictable cache.
    private val cacheDirProvider: () -> File = { requireNotNull(context).filesDir },
    private val canRequestPackageInstallsProvider: () -> Boolean = {
        val ctx = context
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    },
    private val allowedHosts: Set<String> = ALLOWED_DOWNLOAD_REDIRECT_HOSTS,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val policyGate: OtaPolicyGate? = null
) {

    private val _otaState = MutableStateFlow<OtaState>(OtaState.Idle)
    val otaState: StateFlow<OtaState> = _otaState.asStateFlow()

    private val operationMutex = Mutex()
    private val pendingStore: PendingOtaDownloadStore
        get() = PendingOtaDownloadStore(File(cacheDirProvider(), "ota_updates"))

    @Volatile
    private var activeDownloadCall: okhttp3.Call? = null

    private val operationSequence = AtomicLong(0L)
    private val cancelledThroughSequence = AtomicLong(0L)

    @Volatile
    private var activeDownloadSequence: Long? = null

    private fun markCancelledUpTo(sequence: Long) {
        while (true) {
            val current = cancelledThroughSequence.get()
            if (current >= sequence) return
            if (cancelledThroughSequence.compareAndSet(current, sequence)) return
        }
    }

    private fun isOperationCancelled(sequence: Long): Boolean =
        cancelledThroughSequence.get() >= sequence

    private fun abortIfCancelled(sequence: Long, store: PendingOtaDownloadStore): Boolean {
        if (!isOperationCancelled(sequence)) return false
        store.clear()
        _otaState.value = OtaState.Idle
        return true
    }

    companion object {
        const val OFFICIAL_REPO = "tpeditz/Private-vault-android-v2"
        const val OFFICIAL_APPLICATION_ID = "com.tpeditz.privatevault.v2"
        const val EXPECTED_RELEASE_SIGNER_CERT_SHA256 =
            "3b:ee:ff:13:8b:71:61:68:b2:f1:66:98:3d:42:49:6b:9d:24:f6:29:b7:5e:e2:5b:da:fd:16:67:6f:06:a7:70"

        private const val MAX_MANIFEST_BYTES = 1L * 1024L * 1024L // 1 MiB
        private const val MAX_APK_DOWNLOAD_BYTES = 250L * 1024L * 1024L // 250 MiB

        private val ALLOWED_DOWNLOAD_REDIRECT_HOSTS = setOf(
            "github.com",
            "raw.githubusercontent.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        fun getInstalledVersionCode(context: Context): Long {
            return try {
                val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.PackageInfoFlags.of(0)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pInfo.versionCode.toLong()
                }
            } catch (_: Exception) {
                BuildConfig.VERSION_CODE.toLong()
            }
        }

        fun getInstalledSignerSha256Digests(context: Context): Set<String> {
            val results = HashSet<String>()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val pInfo = context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )
                    val signingInfo = pInfo.signingInfo ?: return results
                    val signatures = if (signingInfo.hasMultipleSigners()) {
                        signingInfo.apkContentsSigners
                    } else {
                        signingInfo.signingCertificateHistory
                    }
                    signatures?.forEach { sig ->
                        results.add(sha256Hex(sig.toByteArray()).lowercase(Locale.US))
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val pInfo = context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNATURES
                    )
                    @Suppress("DEPRECATION")
                    pInfo.signatures?.forEach { sig ->
                        results.add(sha256Hex(sig.toByteArray()).lowercase(Locale.US))
                    }
                }
            } catch (_: Exception) {
            }
            return results
        }

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    suspend fun syncPolicySnapshot(forceRefresh: Boolean = true): PolicySyncResult? =
        policyGate?.syncPolicySnapshot(forceRefresh)

    fun currentCachedPolicySnapshot(): TrustedControlPolicySnapshot? =
        policyGate?.currentCachedSnapshot()

    suspend fun checkForUpdates(
        manifestUrl: String = BuildConfig.UPDATE_MANIFEST_URL,
        isUserInitiated: Boolean = true
    ): OtaState = withContext(Dispatchers.IO) {
        if (!operationMutex.tryLock()) return@withContext _otaState.value
        try {
            val previous = _otaState.value
            // Checking must never discard a verified candidate or interrupt a download.
            if (previous.isPendingInstallation || previous is OtaState.Downloading ||
                previous is OtaState.Verifying || previous is OtaState.Checking) {
                return@withContext previous
            }
            _otaState.value = OtaState.Checking

            try {
                val gateResolution = policyGate?.resolveEligibleCheckTarget()
                var targetManifestUrl = manifestUrl
                var approvedChannel = ReleaseChannel.STABLE
                var approvedPriority = ReleasePriority.OPTIONAL
                var expectedRelease: com.tpeditz.privatevault.v2.policy.ApprovedReleaseRecord? = null

                when (gateResolution) {
                    is OtaCheckPolicyResolution.Deferred -> {
                        val deferred = OtaState.PolicyDeferred(
                            title = gateResolution.title,
                            detail = gateResolution.detail,
                            channel = gateResolution.channel,
                            versionName = gateResolution.versionName
                        )
                        _otaState.value = deferred
                        return@withContext deferred
                    }

                    is OtaCheckPolicyResolution.NoUpdateNeeded -> {
                        val upToDate = OtaState.UpToDate(
                            BuildConfig.VERSION_NAME,
                            installedVersionCodeProvider()
                        )
                        _otaState.value = upToDate
                        return@withContext upToDate
                    }

                    is OtaCheckPolicyResolution.FetchApprovedManifest -> {
                        expectedRelease = gateResolution.release
                        targetManifestUrl = gateResolution.release.manifestUrl
                        approvedChannel = gateResolution.release.channel
                        approvedPriority = gateResolution.release.priority
                    }

                    null -> Unit
                }

                validateManifestUrl(targetManifestUrl)
                val request = Request.Builder().url(targetManifestUrl).get().build()
                val manifestJsonString = executeWithRedirects(request, maxHops = 3)
                val manifest = parseAndValidateManifest(manifestJsonString)

                if (expectedRelease != null) {
                    val parityErr = verifyManifestMatchesApprovedRelease(manifest, expectedRelease)
                    if (parityErr != null) {
                        throw IllegalArgumentException(parityErr)
                    }
                }

                val currentVersionCode = installedVersionCodeProvider()
                val currentVersionName = BuildConfig.VERSION_NAME

                if (manifest.versionCode > currentVersionCode) {
                    val showPrompt = !isUserInitiated && (
                        previous !is OtaState.UpdateAvailable ||
                            previous.manifest.versionCode != manifest.versionCode ||
                            previous.showPromptDialog
                        )
                    val state = OtaState.UpdateAvailable(
                        manifest = manifest,
                        showPromptDialog = showPrompt,
                        channel = approvedChannel,
                        priority = approvedPriority
                    )
                    _otaState.value = state
                    state
                } else {
                    val state = OtaState.UpToDate(currentVersionName, currentVersionCode)
                    _otaState.value = state
                    state
                }
            } catch (e: CancellationException) {
                _otaState.value = OtaState.Idle
                throw e
            } catch (e: HttpStatusException) {
                SafeVaultLogger.w("OTA", "HTTP ${e.code} while checking updates")
                val state = if (e.code == 404) {
                    OtaState.Error(
                        title = "No Release Published Yet",
                        detail = "No public release was found on GitHub yet. You are running Private Vault ${BuildConfig.VERSION_NAME}."
                    )
                } else {
                    OtaState.Error(
                        title = "Update Check Failed",
                        detail = "Server returned status ${e.code}. Please try again later."
                    )
                }
                _otaState.value = state
                state
            } catch (e: java.io.IOException) {
                SafeVaultLogger.w("OTA", "Network error during update check", e)
                val state = OtaState.Error(
                    title = "Connection Error",
                    detail = "Could not connect to GitHub. Check your internet connection and try again."
                )
                _otaState.value = state
                state
            } catch (e: IllegalArgumentException) {
                SafeVaultLogger.w("OTA", "Manifest validation failed during update check", e)
                val state = OtaState.Error(
                    title = "Update Could Not Be Verified",
                    detail = "Update release metadata could not be verified."
                )
                _otaState.value = state
                state
            } catch (e: JSONException) {
                SafeVaultLogger.w("OTA", "Manifest JSON parse failed during update check", e)
                val state = OtaState.Error(
                    title = "Update Could Not Be Verified",
                    detail = "Update release metadata could not be read."
                )
                _otaState.value = state
                state
            } catch (e: Exception) {
                SafeVaultLogger.w("OTA", "Check failed", e)
                val state = OtaState.Error(
                    title = "Update Check Failed",
                    detail = "Could not check for updates."
                )
                _otaState.value = state
                state
            }
        } finally {
            operationMutex.unlock()
        }
    }

    fun dismissUpdatePrompt() {
        val current = _otaState.value
        if (current is OtaState.UpdateAvailable) {
            _otaState.compareAndSet(current, current.copy(showPromptDialog = false))
        }
    }

    private fun verifyManifestMatchesApprovedRelease(
        manifest: UpdateManifest,
        release: com.tpeditz.privatevault.v2.policy.ApprovedReleaseRecord
    ): String? {
        if (manifest.applicationId != OFFICIAL_APPLICATION_ID) {
            return "Release manifest application ID does not match Private Vault."
        }
        if (manifest.versionCode != release.versionCode || manifest.versionName != release.versionName) {
            return "Release metadata version does not match approved release policy."
        }
        val expectedSha = release.apkSha256?.trim()?.lowercase(Locale.US)
        if (expectedSha.isNullOrBlank() || manifest.sha256.lowercase(Locale.US) != expectedSha) {
            return "Release APK SHA-256 checksum does not match freshly approved release metadata."
        }
        val expectedSize = release.apkSizeBytes
        if (expectedSize == null || expectedSize <= 0L || manifest.sizeBytes != expectedSize) {
            return "Release APK byte size does not match freshly approved release metadata."
        }
        val manifestCert = PolicyFormatters.normalizeSha256(manifest.signingCertSha256)
        val approvedCert = PolicyFormatters.normalizeSha256(release.signingCertSha256)
        if (manifestCert != approvedCert || manifestCert != PolicyFormatters.normalizeSha256(EXPECTED_RELEASE_SIGNER_CERT_SHA256)) {
            return "Release signing certificate does not match approved certificate."
        }
        val expectedApkPrefix = "https://github.com/$OFFICIAL_REPO/releases/download/v${release.versionName}/"
        if (!manifest.apkUrl.startsWith(expectedApkPrefix)) {
            return "Release APK URL does not match official tagged release path."
        }
        return null
    }

    private fun handlePolicyAuthorizationFailure(
        auth: InstallAuthorizationDecision,
        fallbackVersionName: String,
        store: PendingOtaDownloadStore
    ): OtaState.PolicyDeferred {
        return when (auth) {
            is InstallAuthorizationDecision.Paused -> OtaState.PolicyDeferred(
                title = "Update Unavailable",
                detail = UNABLE_PAUSED_MESSAGE,
                channel = auth.release.channel,
                versionName = auth.release.versionName
            )
            is InstallAuthorizationDecision.Withdrawn -> {
                store.clear()
                OtaState.PolicyDeferred(
                    title = "Update Withdrawn",
                    detail = auth.detail,
                    channel = auth.release.channel,
                    versionName = auth.release.versionName
                )
            }
            is InstallAuthorizationDecision.VerificationUnavailable -> OtaState.PolicyDeferred(
                title = auth.title,
                detail = UNABLE_TO_VERIFY_UPDATE_MESSAGE,
                versionName = fallbackVersionName
            )
            is InstallAuthorizationDecision.Deferred -> OtaState.PolicyDeferred(
                title = auth.title,
                detail = auth.detail,
                channel = auth.blockedRelease?.channel,
                versionName = auth.blockedRelease?.versionName ?: fallbackVersionName
            )
            is InstallAuthorizationDecision.Authorized -> error("Authorized state passed to failure handler")
        }
    }

    suspend fun startDownload(manifest: UpdateManifest): Unit = withContext(Dispatchers.IO) {
        val opSeq = operationSequence.incrementAndGet()
        operationMutex.lock()
        try {
            val store = pendingStore
            if (abortIfCancelled(opSeq, store)) return@withContext
            if (_otaState.value.isPendingInstallation) return@withContext
            activeDownloadSequence = opSeq
            if (policyGate != null) {
                val auth = policyGate.authorizeDownloadOrInstall(manifest.versionCode, forceRefresh = true)
                if (abortIfCancelled(opSeq, store)) return@withContext
                when (auth) {
                    is InstallAuthorizationDecision.Authorized -> {
                        val parityErr = verifyManifestMatchesApprovedRelease(manifest, auth.release)
                        if (parityErr != null) {
                            _otaState.value = OtaState.Error(
                                title = "Update Could Not Be Verified",
                                detail = parityErr
                            )
                            return@withContext
                        }
                    }
                    else -> {
                        _otaState.value = handlePolicyAuthorizationFailure(auth, manifest.versionName, store)
                        return@withContext
                    }
                }
            }
            if (abortIfCancelled(opSeq, store)) return@withContext
            _otaState.value = OtaState.Downloading(manifest, 0L, manifest.sizeBytes)

            store.clear()
            val targetApk = store.apkFile(manifest.versionCode)
            targetApk.parentFile?.mkdirs()
            var currentUrl = manifest.apkUrl

            try {
                var hopCount = 0
                var finalResponse: Response? = null

                while (hopCount < 5) {
                    if (abortIfCancelled(opSeq, store)) return@withContext
                    validateDownloadHopUrl(currentUrl)
                    val request = Request.Builder().url(currentUrl).get().build()
                    val call = httpClient.newCall(request)
                    activeDownloadCall = call
                    if (isOperationCancelled(opSeq)) {
                        call.cancel()
                        activeDownloadCall = null
                        store.clear()
                        _otaState.value = OtaState.Idle
                        return@withContext
                    }
                    val response = call.execute()

                    if (response.isRedirect) {
                        val location = response.header("Location")
                        response.close()
                        require(!location.isNullOrBlank()) { "Redirect missing Location header." }
                        currentUrl = resolveRedirect(currentUrl, location)
                        hopCount++
                        continue
                    }

                    if (!response.isSuccessful) {
                        val code = response.code
                        response.close()
                        throw HttpStatusException(code)
                    }
                    finalResponse = response
                    break
                }

                val response = finalResponse ?: throw IllegalArgumentException("Too many redirects.")
                response.use { okResp ->
                    val body = okResp.body ?: throw IllegalArgumentException("Response body is empty.")
                    val declaredLen = body.contentLength()
                    require(declaredLen <= MAX_APK_DOWNLOAD_BYTES) {
                        "Update package exceeds maximum supported size limit."
                    }
                    val totalBytes = if (declaredLen > 0) declaredLen else manifest.sizeBytes
                    if (isOperationCancelled(opSeq)) {
                        return@use
                    }

                    body.byteStream().use { input ->
                        FileOutputStream(targetApk).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var bytesDownloaded = 0L
                            var read: Int
                            var cancelledDuringRead = false
                            while (input.read(buffer).also { read = it } != -1) {
                                if (isOperationCancelled(opSeq)) {
                                    cancelledDuringRead = true
                                    break
                                }
                                bytesDownloaded += read.toLong()
                                require(bytesDownloaded <= MAX_APK_DOWNLOAD_BYTES) {
                                    "Update package exceeded maximum size limit during download."
                                }
                                output.write(buffer, 0, read)
                                if (!isOperationCancelled(opSeq)) {
                                    _otaState.value = OtaState.Downloading(manifest, bytesDownloaded, totalBytes)
                                }
                            }
                            if (!cancelledDuringRead) {
                                output.flush()
                                output.fd.sync()
                            }
                        }
                    }
                }

                if (abortIfCancelled(opSeq, store)) return@withContext
                _otaState.value = OtaState.Verifying(manifest)
                val certSha256 = verifyCandidateApkFile(targetApk, manifest)

                if (abortIfCancelled(opSeq, store)) return@withContext
                // Commit metadata only after cryptographic verification succeeds.
                store.save(manifest)
                if (abortIfCancelled(opSeq, store)) return@withContext
                _otaState.value = pendingInstallState(manifest, targetApk, certSha256, canRequestPackageInstallsProvider())
                if (abortIfCancelled(opSeq, store)) return@withContext
            } catch (e: CancellationException) {
                store.clear()
                _otaState.value = OtaState.Idle
                throw e
            } catch (e: HttpStatusException) {
                store.clear()
                if (isOperationCancelled(opSeq)) {
                    _otaState.value = OtaState.Idle
                    return@withContext
                }
                SafeVaultLogger.w("OTA", "HTTP ${e.code} while downloading update")
                _otaState.value = OtaState.Error(
                    title = "Download Failed",
                    detail = "Server returned status ${e.code}. Please try again later.",
                    recoverableManifest = manifest
                )
            } catch (e: java.io.IOException) {
                store.clear()
                if (isOperationCancelled(opSeq)) {
                    _otaState.value = OtaState.Idle
                    return@withContext
                }
                SafeVaultLogger.e("OTA", "Download/verify I/O error", e)
                _otaState.value = OtaState.Error(
                    title = "Download Interrupted",
                    detail = "Could not download the update. Check your internet connection and try again.",
                    recoverableManifest = manifest
                )
            } catch (e: Exception) {
                store.clear()
                if (isOperationCancelled(opSeq)) {
                    _otaState.value = OtaState.Idle
                    return@withContext
                }
                SafeVaultLogger.e("OTA", "Download/verify error", e)
                val friendlyDetail = when {
                    e is IllegalArgumentException && e.message?.contains("APK") == true ->
                        "The downloaded update failed security verification and was removed."
                    e is IllegalArgumentException && e.message?.contains("host", ignoreCase = true) == true ->
                        "Update download host could not be verified."
                    else -> "Could not prepare update installation. Check your connection and try again."
                }
                _otaState.value = OtaState.Error(
                    title = "Update Could Not Be Verified",
                    detail = friendlyDetail,
                    recoverableManifest = manifest
                )
            } finally {
                activeDownloadCall = null
            }
        } finally {
            activeDownloadSequence = null
            abortIfCancelled(opSeq, pendingStore)
            operationMutex.unlock()
        }
    }

    // Called from the activity foreground and the Settings activity-result callback.
    // Also recovers a verified download after Android kills/recreates the process.
    suspend fun recheckInstallPermissionAndVerifyCandidate(): OtaState = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            val opSeq = operationSequence.incrementAndGet()
            val current = _otaState.value
            if (!current.isPendingInstallation && current !is OtaState.Idle && current !is OtaState.PolicyDeferred) {
                return@withLock current
            }
            val store = pendingStore
            var manifest: UpdateManifest? = null
            try {
                val saved = store.readManifestJson()
                if (saved == null) {
                    if (!current.isPendingInstallation) {
                        store.clear() // clean up any interrupted, unverified download
                        if (current is OtaState.PolicyDeferred) {
                            _otaState.value = OtaState.Idle
                            return@withLock OtaState.Idle
                        }
                        return@withLock current
                    }
                    manifest = current.pendingManifest
                    throw IllegalStateException("Downloaded update is missing its metadata")
                }
                val parsed = parseAndValidateManifest(saved)
                manifest = parsed
                if (parsed.versionCode <= installedVersionCodeProvider()) {
                    store.clear()
                    _otaState.value = OtaState.Idle
                    return@withLock OtaState.Idle
                }
                val apk = store.apkFile(parsed.versionCode)
                val cert = verifyCandidateApkFile(apk, parsed)
                if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                if (policyGate != null) {
                    val auth = policyGate.authorizeDownloadOrInstall(parsed.versionCode, forceRefresh = true)
                    if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                    when (auth) {
                        is InstallAuthorizationDecision.Authorized -> {
                            val parityErr = verifyManifestMatchesApprovedRelease(parsed, auth.release)
                            if (parityErr != null) {
                                store.clear()
                                val errState = OtaState.Error(
                                    title = "Update Could Not Be Verified",
                                    detail = parityErr
                                )
                                _otaState.value = errState
                                if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                                return@withLock errState
                            }
                        }
                        else -> {
                            val deferred = handlePolicyAuthorizationFailure(auth, parsed.versionName, store)
                            _otaState.value = deferred
                            if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                            return@withLock deferred
                        }
                    }
                }
                if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                val next = pendingInstallState(parsed, apk, cert, canRequestPackageInstallsProvider())
                _otaState.value = next
                if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                next
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.clear()
                if (isOperationCancelled(opSeq)) {
                    _otaState.value = OtaState.Idle
                    return@withLock OtaState.Idle
                }
                SafeVaultLogger.w("OTA", "Pending candidate re-verification failed")
                val error = OtaState.Error(
                    title = "Update Needs Re-Download",
                    detail = "The saved update is missing or could not be verified. Download it again to continue.",
                    recoverableManifest = manifest
                )
                _otaState.value = error
                if (abortIfCancelled(opSeq, store)) return@withLock OtaState.Idle
                error
            } finally {
                abortIfCancelled(opSeq, store)
            }
        }
    }

    fun cancelActiveDownload() {
        markCancelledUpTo(operationSequence.get())
        activeDownloadCall?.cancel()
        activeDownloadCall = null
        // An active operation performs its cleanup before releasing the mutex.
        if (operationMutex.tryLock()) {
            try {
                markCancelledUpTo(operationSequence.get())
                pendingStore.clear()
                _otaState.value = OtaState.Idle
            } finally {
                operationMutex.unlock()
            }
        } else {
            markCancelledUpTo(operationSequence.get())
            activeDownloadCall?.cancel()
            if (activeDownloadSequence != null ||
                _otaState.value.isPendingInstallation ||
                _otaState.value is OtaState.Downloading ||
                _otaState.value is OtaState.Verifying ||
                _otaState.value is OtaState.PolicyDeferred
            ) {
                _otaState.value = OtaState.Idle
            }
        }
    }

    suspend fun launchPackageInstaller(apkFile: File) = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            val opSeq = operationSequence.incrementAndGet()
            val ctx = context ?: return@withLock
            val current = _otaState.value
            val manifest = current.pendingManifest ?: return@withLock
            val store = pendingStore
            // Never open an arbitrary file or an installer without a current verified candidate.
            val expectedApk = store.apkFile(manifest.versionCode)
            if (expectedApk != apkFile) return@withLock
            try {
                val cert = verifyCandidateApkFile(expectedApk, manifest)
                if (abortIfCancelled(opSeq, store)) return@withLock
                if (policyGate != null) {
                    val auth = policyGate.authorizeDownloadOrInstall(manifest.versionCode, forceRefresh = true)
                    if (abortIfCancelled(opSeq, store)) return@withLock
                    when (auth) {
                        is InstallAuthorizationDecision.Authorized -> {
                            val parityErr = verifyManifestMatchesApprovedRelease(manifest, auth.release)
                            if (parityErr != null) {
                                store.clear()
                                _otaState.value = OtaState.Error(
                                    title = "Update Could Not Be Verified",
                                    detail = parityErr
                                )
                                return@withLock
                            }
                        }
                        else -> {
                            _otaState.value = handlePolicyAuthorizationFailure(auth, manifest.versionName, store)
                            return@withLock
                        }
                    }
                }
                if (abortIfCancelled(opSeq, store)) return@withLock
                if (!canRequestPackageInstallsProvider()) {
                    _otaState.value = pendingInstallState(manifest, expectedApk, cert, false)
                    return@withLock
                }
                _otaState.value = pendingInstallState(manifest, expectedApk, cert, true)
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", expectedApk)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                // Android's installer still requires explicit user confirmation.
                withContext(Dispatchers.Main) main@{
                    if (isOperationCancelled(opSeq)) {
                        _otaState.value = OtaState.Idle
                        return@main
                    }
                    runCatching { ctx.startActivity(installIntent) }.onFailure {
                        if (!isOperationCancelled(opSeq)) {
                            // Keep the candidate available for another installation attempt.
                            _otaState.value = pendingInstallState(manifest, expectedApk, cert, canRequestPackageInstallsProvider())
                        }
                    }
                }
                abortIfCancelled(opSeq, store)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.clear()
                if (isOperationCancelled(opSeq)) {
                    _otaState.value = OtaState.Idle
                    return@withLock
                }
                _otaState.value = OtaState.Error(
                    title = "Update Could Not Be Verified",
                    detail = "Verification failed before install. Download the update again.",
                    recoverableManifest = manifest
                )
            } finally {
                abortIfCancelled(opSeq, store)
            }
        }
    }

    fun unknownSourcesSettingsIntent(): Intent? {
        val ctx = context ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
        } else null
    }

    fun verifyCandidateApkFile(apkFile: File, manifest: UpdateManifest): String {
        require(apkFile.exists() && apkFile.isFile) { "Candidate APK file does not exist." }
        if (manifest.sizeBytes > 0L) {
            require(apkFile.length() == manifest.sizeBytes) {
                "APK byte size mismatch. Expected ${manifest.sizeBytes}, got ${apkFile.length()}."
            }
        }

        // SHA-256 Digest verification
        val digest = sha256OfFile(apkFile)
        require(digest.equals(manifest.sha256, ignoreCase = true)) {
            "APK SHA-256 digest mismatch."
        }

        // Verify cryptographic signature via ApkVerifier
        val verifier = ApkVerifier.Builder(apkFile).build()
        val result = verifier.verify()
        require(result.isVerified) { "APK signature verification failed." }

        val signerCerts = result.signerCertificates
        require(signerCerts.size == 1) { "Candidate APK must have exactly one trusted signer." }

        val candidateCertSha256List = signerCerts.map { cert ->
            sha256Hex(cert.encoded).lowercase(Locale.US)
        }

        // Must match either installed app's signer or official permanent release signer certificate
        val installedSigners = installedSignerDigestsProvider()
        val normalizedExpected = EXPECTED_RELEASE_SIGNER_CERT_SHA256.replace(":", "").lowercase(Locale.US)
        val normalizedManifestCert = manifest.signingCertSha256.replace(":", "").lowercase(Locale.US)

        val matchesInstalled = candidateCertSha256List.any { installedSigners.contains(it) }
        val matchesExpectedRelease = candidateCertSha256List.any { it.replace(":", "") == normalizedExpected }
        val matchesManifestCert = candidateCertSha256List.any { it.replace(":", "") == normalizedManifestCert }

        require((matchesInstalled || matchesExpectedRelease) && matchesManifestCert) {
            "APK signing certificate does not match trusted Private Vault signing certificate."
        }

        // Package metadata verification
        val pInfo = archiveInfoParser(context, apkFile)
            ?: throw IllegalArgumentException("Could not parse package metadata from candidate APK.")

        require(pInfo.packageName == OFFICIAL_APPLICATION_ID) {
            "Package ID mismatch: expected $OFFICIAL_APPLICATION_ID, got ${pInfo.packageName}."
        }
        val appInfo = pInfo.applicationInfo
        if (appInfo != null) {
            require((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
                "Debuggable APK candidate rejected for production update."
            }
        }

        val apkVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pInfo.versionCode.toLong()
        }
        require(apkVersionCode == manifest.versionCode.toLong()) {
            "Candidate APK versionCode ($apkVersionCode) does not match manifest versionCode (${manifest.versionCode})."
        }
        if (!pInfo.versionName.isNullOrBlank()) {
            require(pInfo.versionName == manifest.versionName) {
                "Candidate APK versionName (${pInfo.versionName}) does not match manifest (${manifest.versionName})."
            }
        }
        val currentVersionCode = installedVersionCodeProvider()
        require(apkVersionCode > currentVersionCode) {
            "Downgrade or duplicate versionCode rejected ($apkVersionCode <= $currentVersionCode)."
        }

        return candidateCertSha256List.first()
    }

    private fun sha256OfFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            var read: Int
            while (fis.read(buf).also { read = it } != -1) {
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun parseAndValidateManifest(jsonString: String): UpdateManifest {
        val root = JSONObject(jsonString)
        val schemaVer = root.optInt("schemaVersion", -1)
        require(schemaVer == 1) { "Unsupported manifest schema version: $schemaVer" }

        val appId = root.getString("applicationId")
        require(appId == OFFICIAL_APPLICATION_ID) { "Manifest applicationId mismatch: $appId" }

        val vCode = root.getInt("versionCode")
        require(vCode > 0) { "Invalid manifest versionCode: $vCode" }
        val vName = root.getString("versionName").trim()
        require(vName.isNotBlank()) { "Manifest versionName cannot be empty." }

        val apkUrl = root.getString("apkUrl").trim()
        validateDownloadHopUrl(apkUrl)

        val sha256 = root.getString("sha256").trim().lowercase(Locale.US)
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid SHA-256 checksum format."
        }

        val sizeBytes = root.optLong("sizeBytes", 0L)
        require(sizeBytes >= 0L && sizeBytes <= MAX_APK_DOWNLOAD_BYTES) {
            "Update package exceeds maximum supported size limit."
        }
        val publishedAt = root.optString("publishedAt", "")
        val notes = root.optString("releaseNotes", "")
        val certSha256 = root.getString("signingCertSha256").trim()
        val normalizedManifestCert = certSha256.replace(":", "").lowercase(Locale.US)
        val normalizedExpectedCert = EXPECTED_RELEASE_SIGNER_CERT_SHA256.replace(":", "").lowercase(Locale.US)
        require(normalizedManifestCert == normalizedExpectedCert) {
            "Manifest signingCertSha256 does not match Private Vault official release certificate."
        }

        return UpdateManifest(
            schemaVersion = schemaVer,
            applicationId = appId,
            versionCode = vCode,
            versionName = vName,
            apkUrl = apkUrl,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            publishedAt = publishedAt,
            releaseNotes = notes,
            signingCertSha256 = certSha256
        )
    }

    private fun validateManifestUrl(url: String) {
        val uri = URI(url)
        require(uri.scheme.equals("https", ignoreCase = true)) { "Manifest URL must use HTTPS." }
        require(uri.userInfo == null) { "Credentials in manifest URL rejected." }
        val host = uri.host?.lowercase(Locale.US)
            ?: throw IllegalArgumentException("Missing host in manifest URL.")
        require(allowedHosts.contains(host)) { "Untrusted manifest host rejected: $host" }
    }

    private fun validateDownloadHopUrl(url: String) {
        val uri = URI(url)
        require(uri.scheme.equals("https", ignoreCase = true)) { "Download URL must use HTTPS." }
        require(uri.userInfo == null) { "Credentials in download URL rejected." }
        val host = uri.host?.lowercase(Locale.US)
            ?: throw IllegalArgumentException("Missing host in download URL.")
        require(allowedHosts.contains(host)) {
            "Untrusted download host rejected: $host"
        }
    }

    private fun resolveRedirect(base: String, location: String): String {
        return URI(base).resolve(location).toString()
    }

    private class HttpStatusException(val code: Int) : Exception("HTTP status $code")

    private fun executeWithRedirects(request: Request, maxHops: Int): String {
        var currentReq = request
        var hops = 0
        while (hops <= maxHops) {
            val response = httpClient.newCall(currentReq).execute()
            if (response.isRedirect) {
                val loc = response.header("Location")
                response.close()
                require(!loc.isNullOrBlank()) { "Redirect without Location header." }
                val targetUrl = resolveRedirect(currentReq.url.toString(), loc)
                validateDownloadHopUrl(targetUrl)
                currentReq = Request.Builder().url(targetUrl).get().build()
                hops++
                continue
            }
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw HttpStatusException(code)
            }
            return response.use {
                val body = it.body ?: throw IllegalArgumentException("Missing update manifest.")
                val limit = 256 * 1024L
                require(body.contentLength() <= limit) { "Update manifest is too large." }
                val out = java.io.ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    var count: Int
                    while (input.read(buffer).also { count = it } != -1) {
                        require(out.size().toLong() + count <= limit) { "Update manifest is too large." }
                        out.write(buffer, 0, count)
                    }
                }
                out.toString("UTF-8")
            }
        }
        throw IllegalArgumentException("Too many redirects.")
    }
}
