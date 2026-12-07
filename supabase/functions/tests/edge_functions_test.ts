import { assertEquals, assertRejects, assertThrows } from "jsr:@std/assert@1";
import {
  MAX_FEEDBACK_BODY_BYTES,
  OFFICIAL_APP_ID,
  OFFICIAL_SIGNING_CERT_SHA256,
  PayloadTooLargeError,
  ReleaseFetchTimeoutError,
  StreamingSha256,
  decodeJwtAalClaim,
  expectedGitHubManifestUrl,
  extractClientRateLimitKey,
  fetchAndVerifyApk,
  fetchAndVerifyManifest,
  fetchWithTrustedRedirects,
  mapReleaseControlRpcError,
  parseBoundedJsonBody,
  parseUnambiguousIsoTimestamp,
  resolveFeedbackCors,
  resolveReleaseControlCors,
  validateEffectiveSchedule,
  validateFeedbackInput,
  validateGitHubUpdateManifest,
  validateReleaseControlRequest,
  validateTrustedGitHubHttpsUrl,
  verifyApkBinaryStream,
} from "../_shared/releaseValidation.ts";
import { handleSubmitFeedbackRequest } from "../submit-feedback/handler.ts";

Deno.test("expectedGitHubManifestUrl enforces strict semver and official repo", () => {
  assertEquals(
    expectedGitHubManifestUrl("2.1.0"),
    "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.0/update.json",
  );
  assertThrows(() => expectedGitHubManifestUrl("2.1.0-beta"));
  assertThrows(() => expectedGitHubManifestUrl("../evil"));
});

Deno.test("validateGitHubUpdateManifest verifies official appId, cert, and hosts", () => {
  const validManifest = {
    schemaVersion: 1,
    applicationId: "com.tpeditz.privatevault.v2",
    versionCode: 6,
    versionName: "2.1.0",
    sha256: "a".repeat(64),
    sizeBytes: 12_345_678,
    signingCertSha256: OFFICIAL_SIGNING_CERT_SHA256,
    apkUrl: "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.0/private-vault.apk",
  };
  const verified = validateGitHubUpdateManifest(validManifest, "2.1.0", 6);
  assertEquals(verified.versionCode, 6);
  assertEquals(verified.signingCertSha256, OFFICIAL_SIGNING_CERT_SHA256);

  assertThrows(() =>
    validateGitHubUpdateManifest({ ...validManifest, applicationId: "com.fake.app" }, "2.1.0", 6)
  );
  assertThrows(() =>
    validateGitHubUpdateManifest({ ...validManifest, signingCertSha256: "0".repeat(64) }, "2.1.0", 6)
  );
  assertThrows(() =>
    validateGitHubUpdateManifest({
      ...validManifest,
      apkUrl: "https://evil.example.com/private-vault.apk",
    }, "2.1.0", 6)
  );
});

Deno.test("validateTrustedGitHubHttpsUrl rejects HTTP and credentials", () => {
  assertThrows(() => validateTrustedGitHubHttpsUrl("http://github.com/a/b"));
  assertThrows(() => validateTrustedGitHubHttpsUrl("https://user:pass@github.com/a/b"));
  assertThrows(() => validateTrustedGitHubHttpsUrl("https://attacker.example/private-vault.apk"));
});

Deno.test("decodeJwtAalClaim detects AAL1 vs AAL2 accurately", () => {
  const encodePart = (obj: unknown) =>
    btoa(JSON.stringify(obj)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
  const fakeAal2 = `${encodePart({ alg: "HS256" })}.${encodePart({ aal: "aal2", sub: "u1" })}.sig`;
  const fakeAal1 = `${encodePart({ alg: "HS256" })}.${encodePart({ aal: "aal1", sub: "u1" })}.sig`;
  assertEquals(decodeJwtAalClaim(fakeAal2), "aal2");
  assertEquals(decodeJwtAalClaim(fakeAal1), "aal1");
  assertEquals(decodeJwtAalClaim("not.a.valid.jwt.token"), null);
});

Deno.test("validateFeedbackInput requires explicit consent and bounded message", () => {
  const ok = validateFeedbackInput({
    category: "suggestion",
    message: "Please add dark icon option",
    contact: "  ",
    app_version: "2.1.0",
    consent: true,
  });
  assertEquals(ok.contact, null);
  assertEquals(ok.consent, true);

  assertThrows(() =>
    validateFeedbackInput({ category: "bug", message: "No consent", consent: false })
  );
  assertThrows(() =>
    validateFeedbackInput({ category: "invalid", message: "Bad cat", consent: true })
  );
  assertThrows(() =>
    validateFeedbackInput({ category: "bug", message: "a".repeat(3001), consent: true })
  );
});

Deno.test("StreamingSha256 matches WebCrypto SHA-256 across chunk boundaries", async () => {
  const payload = new TextEncoder().encode("PrivateVault-APK-Stream-Test-Payload-" + "x".repeat(500));
  const expectedBuf = await crypto.subtle.digest("SHA-256", payload);
  const expectedHex = Array.from(new Uint8Array(expectedBuf))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  const hasher = new StreamingSha256();
  hasher.update(payload.subarray(0, 17));
  hasher.update(payload.subarray(17, 79));
  hasher.update(payload.subarray(79));
  assertEquals(hasher.digestHex(), expectedHex);
});

Deno.test("verifyApkBinaryStream validates real SHA-256, ZIP magic, and APK Sig Block magic", async () => {
  const header = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00]);
  const sigMagic = new TextEncoder().encode("APK Sig Block 42");
  const full = new Uint8Array(header.length + 100 + sigMagic.length);
  full.set(header, 0);
  full.set(sigMagic, header.length + 50);

  const digestBuf = await crypto.subtle.digest("SHA-256", full);
  const shaHex = Array.from(new Uint8Array(digestBuf))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  const makeStream = (bytes: Uint8Array) =>
    new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(bytes.subarray(0, 31));
        controller.enqueue(bytes.subarray(31));
        controller.close();
      },
    });

  const verified = await verifyApkBinaryStream(makeStream(full), full.length, shaHex);
  assertEquals(verified.byteCount, full.length);
  assertEquals(verified.sha256Hex, shaHex);
  assertEquals(verified.hasZipHeader, true);
  assertEquals(verified.hasApkSigningBlockMagic, true);

  await assertRejects(() => verifyApkBinaryStream(makeStream(full), full.length + 1, shaHex));
  await assertRejects(() => verifyApkBinaryStream(makeStream(full), full.length, "0".repeat(64)));

  const nonZip = new Uint8Array(full);
  nonZip[0] = 0x00;
  const nonZipSha = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", nonZip)))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
  await assertRejects(() => verifyApkBinaryStream(makeStream(nonZip), nonZip.length, nonZipSha));
});

Deno.test("resolveReleaseControlCors denies localhost by default and rejects untrusted origins", () => {
  const fakeEnv = (map: Record<string, string>) => ({ get: (k: string) => map[k] });

  const prodOk = resolveReleaseControlCors("https://tpeditz.github.io", fakeEnv({}));
  assertEquals(prodOk.allowed, true);
  assertEquals(prodOk.headers["Access-Control-Allow-Origin"], "https://tpeditz.github.io");

  const localhostDefault = resolveReleaseControlCors("http://localhost:5173", fakeEnv({}));
  assertEquals(localhostDefault.allowed, false);
  assertEquals("Access-Control-Allow-Origin" in localhostDefault.headers, false);

  const localhostOptIn = resolveReleaseControlCors("http://localhost:5173", fakeEnv({ ALLOW_LOCALHOST_CORS: "true" }));
  assertEquals(localhostOptIn.allowed, true);
  assertEquals(localhostOptIn.headers["Access-Control-Allow-Origin"], "http://localhost:5173");

  const evil = resolveReleaseControlCors("https://evil.example", fakeEnv({}));
  assertEquals(evil.allowed, false);
  assertEquals("Access-Control-Allow-Origin" in evil.headers, false);
});

Deno.test("submit-feedback hardening rejects oversized bodies, unknown keys, control chars, and wildcards", async () => {
  const fakeEnv = (map: Record<string, string>) => ({ get: (k: string) => map[k] });
  const nativeNoOrigin = resolveFeedbackCors(null, fakeEnv({}));
  assertEquals(nativeNoOrigin.allowed, true);
  assertEquals("Access-Control-Allow-Origin" in nativeNoOrigin.headers, false);

  const crossOriginRejected = resolveFeedbackCors("https://evil.example", fakeEnv({}));
  assertEquals(crossOriginRejected.allowed, false);

  assertThrows(() =>
    validateFeedbackInput({
      category: "bug",
      message: "Hello",
      consent: true,
      extra_injected_key: "nope",
    })
  );

  const sanitized = validateFeedbackInput({
    category: "other",
    message: "Line1\u0000\u0007\r\nLine2",
    contact: "alice\n@example\t.com",
    app_version: "2.1.1\u0000",
    consent: true,
  });
  assertEquals(sanitized.message, "Line1\nLine2");
  assertEquals(sanitized.contact, "alice @example .com");
  assertEquals(sanitized.app_version, "2.1.1");

  const oversized = JSON.stringify({
    category: "bug",
    consent: true,
    message: "a".repeat(MAX_FEEDBACK_BODY_BYTES + 64),
  });
  const req = new Request("https://example.supabase.co/functions/v1/submit-feedback", {
    method: "POST",
    body: oversized,
    headers: { "content-type": "application/json" },
  });
  await assertRejects(() => parseBoundedJsonBody(req, MAX_FEEDBACK_BODY_BYTES), PayloadTooLargeError);

  const rateHeaders = new Headers({
    "cf-connecting-ip": "203.0.113.5",
    "x-forwarded-for": "198.51.100.1",
  });
  assertEquals(extractClientRateLimitKey(rateHeaders), "203.0.113.5");
});

Deno.test("release-control request & schedule validation enforces strict types, ordering, and safe RPC errors", () => {
  const validId = "11111111-2222-4333-8444-555555555555";
  const parsed = validateReleaseControlRequest({
    release_id: validId,
    action: "update_rollout",
    priority: "critical",
    rollout_percent: 50,
    available_from: "2026-11-01T00:00:00Z",
    clear_available_until: true,
  });
  assertEquals(parsed.releaseId, validId);
  assertEquals(parsed.rolloutPercent, 50);
  assertEquals(parsed.clearAvailableUntil, true);

  assertThrows(() => validateReleaseControlRequest({ release_id: "not-uuid", action: "publish" }));
  assertThrows(() => validateReleaseControlRequest({ release_id: validId, action: "publish", extra: 1 }));
  assertThrows(() => validateReleaseControlRequest({ release_id: validId, action: "update_rollout", rollout_percent: "" }));
  assertThrows(() => validateReleaseControlRequest({ release_id: validId, action: "update_rollout", rollout_percent: false }));
  assertThrows(() => validateReleaseControlRequest({ release_id: validId, action: "update_rollout", priority: "urgent" }));
  assertThrows(() => validateReleaseControlRequest({
    release_id: validId,
    action: "update_rollout",
    available_until: "2026-12-01T00:00:00Z",
    clear_available_until: true,
  }));

  // Schedule ordering checks
  assertThrows(() =>
    validateEffectiveSchedule(
      { availableFrom: "2026-12-10T00:00:00Z", availableUntil: "2026-12-01T00:00:00Z", clearAvailableUntil: false },
      "2026-11-01T00:00:00Z",
      null,
    )
  );
  // Clearing available_until succeeds even if existing available_until was earlier
  validateEffectiveSchedule(
    { availableFrom: "2026-12-10T00:00:00Z", availableUntil: null, clearAvailableUntil: true },
    "2026-11-01T00:00:00Z",
    "2026-11-15T00:00:00Z",
  );

  // Safe RPC error mapping never leaks raw SQL diagnostics
  assertEquals(
    mapReleaseControlRpcError("Cannot resume a release with version_code 6 lower than active published version_code 7"),
    "Cannot resume a version code lower than an existing active published release.",
  );
  assertEquals(
    mapReleaseControlRpcError("ERROR: duplicate key value violates unique constraint \"internal_idx\""),
    "Release transition could not be completed.",
  );
});

Deno.test("parseUnambiguousIsoTimestamp accepts valid ISO-8601 with zone and rejects ambiguous dates", () => {
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00Z", "available_from"), "2026-11-30T12:00:00Z");
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00.123+05:30", "available_until"), "2026-11-30T12:00:00.123+05:30");

  // Reject missing timezone, date-only, slash format, impossible calendar day, bad offset (> ±15:59)
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-11-30T12:00:00", "available_from"));
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-11-30", "available_from"));
  assertThrows(() => parseUnambiguousIsoTimestamp("11/30/2026", "available_from"));
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-02-30T12:00:00Z", "available_until"));
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-11-30T12:00:00+16:00", "available_until"));
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-11-30T12:00:00-16:00", "available_until"));
  assertThrows(() => parseUnambiguousIsoTimestamp("2026-11-30T12:00:00+25:00", "available_until"));

  // Valid PostgreSQL timestamptz edge offsets
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00+14:00", "available_from"), "2026-11-30T12:00:00+14:00");
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00-12:00", "available_from"), "2026-11-30T12:00:00-12:00");
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00+15:59", "available_from"), "2026-11-30T12:00:00+15:59");
  assertEquals(parseUnambiguousIsoTimestamp("2026-11-30T12:00:00-15:59", "available_from"), "2026-11-30T12:00:00-15:59");
});

Deno.test("fetchWithTrustedRedirects enforces bounded timeout and cancels intermediate redirect bodies (PR-02)", async () => {
  const slowFetch: typeof fetch = (_input, init) =>
    new Promise((_resolve, reject) => {
      init?.signal?.addEventListener("abort", () => {
        reject(new DOMException("Aborted", "AbortError"));
      });
    });

  await assertRejects(
    () =>
      fetchWithTrustedRedirects(
        "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.1/update.json",
        "GET",
        { timeoutMs: 25, fetchImpl: slowFetch },
      ),
    ReleaseFetchTimeoutError,
  );

  // Normal redirect followed by 200 OK succeeds and cleans up timer
  let calls = 0;
  const okFetch: typeof fetch = () => {
    calls++;
    if (calls === 1) {
      return Promise.resolve(
        new Response(null, {
          status: 302,
          headers: { location: "https://objects.githubusercontent.com/github-production-release-asset/test" },
        }),
      );
    }
    return Promise.resolve(new Response('{"ok":true}', { status: 200 }));
  };

  const resp = await fetchWithTrustedRedirects(
    "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.1/update.json",
    "GET",
    { timeoutMs: 2000, fetchImpl: okFetch },
  );
  assertEquals(resp.status, 200);
  await resp.body?.cancel();
  assertEquals(calls, 2);
});

Deno.test("fetchAndVerifyManifest & fetchAndVerifyApk enforce whole-operation deadlines and cancel stalled streams (PR-02)", async () => {
  // Build a minimal valid synthetic APK payload (ZIP header + APK Sig Block 42 magic)
  const apkBytes = new Uint8Array([
    0x50, 0x4b, 0x03, 0x04, 0x00, 0x00,
    ...new TextEncoder().encode("APK Sig Block 42"),
    0x01, 0x02, 0x03, 0x04,
  ]);
  const hasher = new StreamingSha256();
  hasher.update(apkBytes);
  const apkSha = hasher.digestHex();
  const manifestUrl = expectedGitHubManifestUrl("2.1.1");
  const apkUrl = "https://github.com/tpeditz/Private-vault-android-v2/releases/download/v2.1.1/private-vault-2.1.1.apk";

  const validManifestJson = JSON.stringify({
    schemaVersion: 1,
    applicationId: OFFICIAL_APP_ID,
    versionName: "2.1.1",
    versionCode: 7,
    sha256: apkSha,
    sizeBytes: apkBytes.byteLength,
    signingCertSha256: OFFICIAL_SIGNING_CERT_SHA256,
    apkUrl,
  });

  // 1. Normal mocked manifest + APK verification succeed
  const okManifest = await fetchAndVerifyManifest(manifestUrl, "2.1.1", 7, {
    timeoutMs: 2000,
    fetchImpl: () => Promise.resolve(new Response(validManifestJson, { status: 200 })),
  });
  assertEquals(okManifest.sha256, apkSha);
  assertEquals(okManifest.sizeBytes, apkBytes.byteLength);

  const okApk = await fetchAndVerifyApk(apkUrl, apkBytes.byteLength, apkSha, {
    timeoutMs: 2000,
    fetchImpl: () => Promise.resolve(new Response(apkBytes, { status: 200 })),
  });
  assertEquals(okApk.sha256Hex, apkSha);
  assertEquals(okApk.hasZipHeader, true);
  assertEquals(okApk.hasApkSigningBlockMagic, true);

  // 2. Stalled manifest body after 200 OK headers times out and cancels the stream
  let manifestStreamCancelled = false;
  const stalledManifestStream = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode('{"appId":'));
    },
    cancel() {
      manifestStreamCancelled = true;
    },
  });
  await assertRejects(
    () =>
      fetchAndVerifyManifest(manifestUrl, "2.1.1", 7, {
        timeoutMs: 30,
        fetchImpl: () => Promise.resolve(new Response(stalledManifestStream, { status: 200 })),
      }),
    ReleaseFetchTimeoutError,
  );
  assertEquals(manifestStreamCancelled, true);

  // 3. Stalled APK body stream mid-transfer times out and cancels the stream
  let apkStreamCancelled = false;
  const stalledApkStream = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(apkBytes.subarray(0, 8));
    },
    cancel() {
      apkStreamCancelled = true;
    },
  });
  await assertRejects(
    () =>
      fetchAndVerifyApk(apkUrl, apkBytes.byteLength, apkSha, {
        timeoutMs: 30,
        fetchImpl: () => Promise.resolve(new Response(stalledApkStream, { status: 200 })),
      }),
    ReleaseFetchTimeoutError,
  );
  assertEquals(apkStreamCancelled, true);
});

Deno.test("resolveFeedbackCors allows native no-Origin requests and rejects untrusted browser Origins", () => {
  const emptyEnv = { get: () => undefined };
  const nativeCors = resolveFeedbackCors(null, emptyEnv);
  assertEquals(nativeCors.allowed, true);

  const untrustedCors = resolveFeedbackCors("https://untrusted.example", emptyEnv);
  assertEquals(untrustedCors.allowed, false);
});

Deno.test("handleSubmitFeedbackRequest accepts native headers and rejects untrusted browser Origin before any write", async () => {
  const envMap: Record<string, string> = {
    SUPABASE_URL: "https://example.supabase.co",
    SUPABASE_SERVICE_ROLE_KEY: "service-role-test",
    FEEDBACK_RATE_PEPPER: "pepper-test",
  };
  const mockEnv = { get: (k: string) => envMap[k] };

  let rpcCalls = 0;
  const mockSubmitRpc = async () => {
    rpcCalls++;
    return { data: "550e8400-e29b-41d4-a716-446655440000", error: null };
  };

  // 1. Untrusted browser Origin must be rejected with 403 before any RPC write
  const evilReq = new Request("https://example.supabase.co/functions/v1/submit-feedback", {
    method: "POST",
    headers: {
      "Origin": "https://untrusted.example",
      "Content-Type": "application/json",
      "apikey": "sb_publishable_test",
    },
    body: JSON.stringify({
      category: "bug",
      message: "Test message",
      app_version: "2.1.1",
      consent: true,
    }),
  });
  const evilResp = await handleSubmitFeedbackRequest(evilReq, { env: mockEnv, submitRpc: mockSubmitRpc });
  assertEquals(evilResp.status, 403);
  assertEquals(rpcCalls, 0);

  // 2. Native request (no Origin, apikey + JSON Content-Type) calls RPC once and returns 201 UUID
  const nativeReq = new Request("https://example.supabase.co/functions/v1/submit-feedback", {
    method: "POST",
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "apikey": "sb_publishable_test",
    },
    body: JSON.stringify({
      category: "suggestion",
      message: "Native feedback test",
      app_version: "2.1.1",
      consent: true,
    }),
  });
  const nativeResp = await handleSubmitFeedbackRequest(nativeReq, { env: mockEnv, submitRpc: mockSubmitRpc });
  assertEquals(nativeResp.status, 201);
  assertEquals(rpcCalls, 1);
  const body = await nativeResp.json();
  assertEquals(body.accepted, true);
  assertEquals(body.feedback_id, "550e8400-e29b-41d4-a716-446655440000");
});
