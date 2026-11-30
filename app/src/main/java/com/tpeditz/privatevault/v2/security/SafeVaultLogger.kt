package com.tpeditz.privatevault.v2.security

import android.util.Log
import com.tpeditz.privatevault.v2.BuildConfig

/**
 * Privacy-safe diagnostic logging utility for PRIVATE VAULT V2.
 * - Debug and info logs are suppressed in release builds (`!BuildConfig.DEBUG`).
 * - Warning and error logs emit only sanitized metadata and exception class names in release
 *   (never raw exception messages, credentials, DEK/KEK bytes, filenames, URIs, or emails).
 */
object SafeVaultLogger {

    private const val TAG_PREFIX = "PrivateVaultV2:"

    fun d(tag: String, message: String) {
        if (!BuildConfig.DEBUG) return
        runCatching { Log.d("$TAG_PREFIX$tag", sanitize(message)) }
    }

    fun i(tag: String, message: String) {
        if (!BuildConfig.DEBUG) return
        runCatching { Log.i("$TAG_PREFIX$tag", sanitize(message)) }
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val safeMsg = sanitize(message)
        if (throwable != null) {
            val safeErr = sanitizeException(throwable)
            runCatching { Log.w("$TAG_PREFIX$tag", "$safeMsg | Exception: $safeErr") }
        } else {
            runCatching { Log.w("$TAG_PREFIX$tag", safeMsg) }
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val safeMsg = sanitize(message)
        if (throwable != null) {
            val safeErr = sanitizeException(throwable)
            runCatching { Log.e("$TAG_PREFIX$tag", "$safeMsg | Error: $safeErr") }
        } else {
            runCatching { Log.e("$TAG_PREFIX$tag", safeMsg) }
        }
    }

    private fun sanitizeException(t: Throwable): String {
        val exName = t.javaClass.simpleName.ifBlank { "Exception" }
        if (!BuildConfig.DEBUG) {
            return exName
        }
        val msg = t.message?.let { sanitize(it) } ?: "No message"
        return "$exName: $msg"
    }

    internal fun sanitize(raw: String): String {
        return raw
            .replace(Regex("(?i)(password|secret|key|dek|kek|token|pin|seed|apikey)=[^&\\s]+"), "$1=[REDACTED]")
            .replace(Regex("(?i)(bearer\\s+)[a-zA-Z0-9_\\-\\.]+"), "$1[REDACTED]")
            .replace(Regex("(content|file)://\\S+"), "$1://[REDACTED]")
            .replace(Regex("[a-zA-Z0-9._%+\\-]+@[a-zA-Z0-9.\\-]+\\.[a-zA-Z]{2,}"), "[REDACTED_EMAIL]")
            .replace(Regex("https?://[^\\s?]+\\?\\S+"), "[REDACTED_URL]")
    }
}
