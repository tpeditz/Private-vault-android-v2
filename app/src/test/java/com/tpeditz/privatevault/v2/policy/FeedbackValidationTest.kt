package com.tpeditz.privatevault.v2.policy

import com.tpeditz.privatevault.v2.BuildConfig
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackValidationTest {

    @Test
    fun feedbackPolicyStateHonorsBuildFlagServerFlagAndMaintenance() {
        val disabledByBuild = PolicyFeedbackState(
            isSupportedByBuild = false,
            isEnabledByServer = true,
            isMaintenanceActive = false
        )
        assertFalse(disabledByBuild.isSubmissionAllowed)
        assertEquals("Feedback is currently unavailable.", disabledByBuild.disabledReason)

        val disabledByServer = PolicyFeedbackState(
            isSupportedByBuild = true,
            isEnabledByServer = false,
            isMaintenanceActive = false
        )
        assertFalse(disabledByServer.isSubmissionAllowed)

        val disabledByMaintenance = PolicyFeedbackState(
            isSupportedByBuild = true,
            isEnabledByServer = true,
            isMaintenanceActive = true
        )
        assertFalse(disabledByMaintenance.isSubmissionAllowed)

        val enabled = PolicyFeedbackState(
            isSupportedByBuild = true,
            isEnabledByServer = true,
            isMaintenanceActive = false
        )
        assertTrue(enabled.isSubmissionAllowed)
        assertEquals(null, enabled.disabledReason)
    }

    @Test
    fun disabledClientMakesZeroNetworkRequests() = runBlocking {
        var requestCount = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(201)
                    .message("Created")
                    .body("{\"accepted\":true,\"feedback_id\":\"fb-should-not-happen\"}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val sender = SupabaseFeedbackClient(
            supabaseUrl = "https://lszjacrrqthhdapzvjok.supabase.co",
            publishableKey = "sb_publishable_test",
            buildFeedbackEnabled = false,
            client = client
        )
        val result = sender.submitFeedback("bug", "Test message", null, consentChecked = true)
        assertTrue(result is SupabaseFeedbackClient.SubmitResult.Rejected)
        assertEquals(0, requestCount)
    }

    @Test
    fun validationEnforcesConsentCategoryAndBoundedLength() {
        assertFalse(PolicyFormatters.validateFeedbackInput("bug", "Crash in export", null, consentChecked = false).isValid)
        assertFalse(PolicyFormatters.validateFeedbackInput("telemetry", "Bad category", null, consentChecked = true).isValid)
        assertFalse(PolicyFormatters.validateFeedbackInput("bug", "   ", null, consentChecked = true).isValid)
        assertFalse(
            PolicyFormatters.validateFeedbackInput(
                "suggestion",
                "a".repeat(PolicyFormatters.MAX_FEEDBACK_LENGTH + 1),
                null,
                consentChecked = true
            ).isValid
        )
        assertFalse(
            PolicyFormatters.validateFeedbackInput(
                "other",
                "Looks great",
                "x".repeat(PolicyFormatters.MAX_CONTACT_LENGTH + 1),
                consentChecked = true
            ).isValid
        )

        val valid = PolicyFormatters.validateFeedbackInput(
            category = "suggestion",
            message = "Please add keyboard shortcut notes.",
            contact = "@user",
            consentChecked = true
        )
        assertTrue(valid.isValid)
    }

    @Test
    fun feedbackClientSendsZeroTelemetryAndHandlesRateLimitsCleanly() = runBlocking {
        var capturedPayload: JSONObject? = null
        var capturedApiKey: String? = null
        var capturedAuthHeader: String? = null
        var capturedOriginHeader: String? = null
        var capturedContentType: String? = null
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedApiKey = req.header("apikey")
                capturedAuthHeader = req.header("Authorization")
                capturedOriginHeader = req.header("Origin")
                capturedContentType = req.body?.contentType()?.toString()
                val buf = Buffer()
                req.body!!.writeTo(buf)
                capturedPayload = JSONObject(buf.readUtf8())
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(201)
                    .message("Created")
                    .body("{\"accepted\":true,\"feedback_id\":\"550e8400-e29b-41d4-a716-446655440000\"}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val sender = SupabaseFeedbackClient(
            supabaseUrl = "https://lszjacrrqthhdapzvjok.supabase.co",
            publishableKey = "sb_publishable_test",
            buildFeedbackEnabled = true,
            client = client
        )

        val ok = sender.submitFeedback(
            category = "suggestion",
            message = "Clean UX suggestion",
            contact = null,
            consentChecked = true,
            appVersion = "2.1.0"
        )
        assertTrue(ok is SupabaseFeedbackClient.SubmitResult.Accepted)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", (ok as SupabaseFeedbackClient.SubmitResult.Accepted).feedbackId)
        assertEquals("sb_publishable_test", capturedApiKey)
        assertEquals(null, capturedAuthHeader)
        assertEquals(null, capturedOriginHeader)
        assertTrue(capturedContentType?.contains("application/json") == true)
        assertEquals(setOf("category", "message", "app_version", "consent"), capturedPayload!!.keys().asSequence().toSet())
        assertTrue(capturedPayload!!.getBoolean("consent"))

        // Malformed, missing, wrong-type, or rejected receipt payloads must NOT succeed
        val invalidBodies = listOf(
            "{\"ok\":true}",
            "{\"accepted\":true,\"feedback_id\":\"fb-123\"}",
            "{\"accepted\":true,\"feedback_id\":\"\"}",
            "{\"accepted\":true}",
            "{\"accepted\":\"true\",\"feedback_id\":\"550e8400-e29b-41d4-a716-446655440000\"}",
            "{\"accepted\":true,\"feedback_id\":12345}",
            "{\"accepted\":false,\"feedback_id\":\"550e8400-e29b-41d4-a716-446655440000\"}"
        )
        for (badBody in invalidBodies) {
            val res = SupabaseFeedbackClient(
                supabaseUrl = "https://lszjacrrqthhdapzvjok.supabase.co",
                publishableKey = "sb_publishable_test",
                buildFeedbackEnabled = true,
                client = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(201)
                            .message("Created")
                            .body(badBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    .build()
            ).submitFeedback("bug", "Message", null, true)
            assertTrue("Expected Rejected for $badBody", res is SupabaseFeedbackClient.SubmitResult.Rejected)
        }

        // Verify 429 rate-limit response produces clean plain-English error
        val rateLimited = SupabaseFeedbackClient(
            supabaseUrl = "https://lszjacrrqthhdapzvjok.supabase.co",
            publishableKey = "sb_publishable_test",
            buildFeedbackEnabled = true,
            client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body("{\"error\":\"Rate limit exceeded\"}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
        ).submitFeedback("bug", "Message", null, true)
        assertTrue(rateLimited is SupabaseFeedbackClient.SubmitResult.Rejected)
        assertTrue((rateLimited as SupabaseFeedbackClient.SubmitResult.Rejected).message.contains("Too many", ignoreCase = true))

        // Verify HTTP 503 preserves draft notice and enforces HTTPS unless loopback test flag set
        val unavailable = SupabaseFeedbackClient(
            supabaseUrl = "https://lszjacrrqthhdapzvjok.supabase.co",
            publishableKey = "sb_publishable_test",
            buildFeedbackEnabled = true,
            client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
        ).submitFeedback("other", "Offline retry draft", null, true)
        assertTrue(unavailable is SupabaseFeedbackClient.SubmitResult.Rejected)
        assertTrue((unavailable as SupabaseFeedbackClient.SubmitResult.Rejected).message.contains("draft was kept", ignoreCase = true))

        val insecureRejected = SupabaseFeedbackClient(
            supabaseUrl = "http://127.0.0.1:54321",
            publishableKey = "sb_publishable_test",
            buildFeedbackEnabled = true,
            allowLoopbackHttpForTesting = false
        ).submitFeedback("bug", "Test http rejection", null, true)
        assertTrue(insecureRejected is SupabaseFeedbackClient.SubmitResult.Rejected)
    }
}
