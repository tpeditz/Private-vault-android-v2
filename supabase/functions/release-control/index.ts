// Protected Release Control Edge Function (Reviewable Only — Do Not Deploy Without Owner/ChatGPT Approval)
// Enforces active admin_roles membership, AAL2 MFA, and independent GitHub release manifest verification.

import { createClient } from "jsr:@supabase/supabase-js@2";
import {
  MAX_RELEASE_CONTROL_BODY_BYTES,
  PayloadTooLargeError,
  ReleaseFetchTimeoutError,
  decodeJwtAalClaim,
  expectedGitHubManifestUrl,
  fetchAndVerifyApk,
  fetchAndVerifyManifest,
  mapReleaseControlRpcError,
  parseBoundedJsonBody,
  resolveReleaseControlCors,
  validateEffectiveSchedule,
  validateReleaseControlRequest,
} from "../_shared/releaseValidation.ts";

function jsonResponse(status: number, body: unknown, cors: HeadersInit): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...cors, "Content-Type": "application/json; charset=utf-8" },
  });
}

Deno.serve(async (req: Request) => {
  const corsResolution = resolveReleaseControlCors(req.headers.get("origin"));
  const cors = corsResolution.headers;
  if (!corsResolution.allowed) {
    return jsonResponse(403, { error: "Origin not permitted." }, cors);
  }
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "POST") return jsonResponse(405, { error: "Method not allowed" }, cors);

  const supabaseUrl = Deno.env.get("SUPABASE_URL");
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY");
  if (!supabaseUrl || !serviceKey || !anonKey) {
    return jsonResponse(500, { error: "Server configuration incomplete." }, cors);
  }

  const authHeader = req.headers.get("authorization") ?? "";
  const token = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
  if (!token) return jsonResponse(401, { error: "Missing bearer token." }, cors);

  const userClient = createClient(supabaseUrl, anonKey, {
    global: { headers: { Authorization: `Bearer ${token}` } },
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { data: userData, error: userErr } = await userClient.auth.getUser(token);
  if (userErr || !userData.user) {
    return jsonResponse(401, { error: "Invalid or expired session." }, cors);
  }

  // Verify AAL2 after Supabase Auth validates signature and expiration cleanly.
  const { data: aalData } = await userClient.auth.mfa.getAuthenticatorAssuranceLevel();
  const aal = aalData?.currentLevel ?? decodeJwtAalClaim(token);
  if (aal !== "aal2") {
    return jsonResponse(403, { error: "Multi-factor authentication (AAL2) is required." }, cors);
  }

  const adminClient = createClient(supabaseUrl, serviceKey, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { data: roleRow, error: roleErr } = await adminClient
    .from("admin_roles")
    .select("user_id, role, active")
    .eq("user_id", userData.user.id)
    .eq("active", true)
    .maybeSingle();

  if (roleErr || !roleRow || (roleRow.role !== "owner" && roleRow.role !== "admin")) {
    return jsonResponse(403, { error: "Active admin role required." }, cors);
  }

  let parsedBody: unknown;
  try {
    parsedBody = await parseBoundedJsonBody(req, MAX_RELEASE_CONTROL_BODY_BYTES);
  } catch (err) {
    if (err instanceof PayloadTooLargeError) {
      return jsonResponse(413, { error: err.message }, cors);
    }
    return jsonResponse(400, { error: "Invalid JSON body." }, cors);
  }

  let validatedReq;
  try {
    validatedReq = validateReleaseControlRequest(parsedBody);
  } catch (err) {
    return jsonResponse(
      400,
      { error: err instanceof Error ? err.message : "Invalid release control request." },
      cors,
    );
  }

  const { data: targetRow, error: fetchErr } = await adminClient
    .from("releases")
    .select("id, version_name, version_code, channel, priority, rollout_percent, available_from, available_until")
    .eq("id", validatedReq.releaseId)
    .maybeSingle();
  if (fetchErr || !targetRow) {
    return jsonResponse(404, { error: "Target release not found." }, cors);
  }

  try {
    validateEffectiveSchedule(validatedReq, targetRow.available_from, targetRow.available_until);
  } catch (err) {
    return jsonResponse(
      400,
      { error: err instanceof Error ? err.message : "Invalid release schedule." },
      cors,
    );
  }

  let verifiedSha: string | null = null;
  let verifiedSize: number | null = null;
  let verifiedCert: string | null = null;

  if (validatedReq.action === "publish" || validatedReq.action === "resume") {
    try {
      const manifestUrl = expectedGitHubManifestUrl(targetRow.version_name);
      const verified = await fetchAndVerifyManifest(
        manifestUrl,
        targetRow.version_name,
        targetRow.version_code,
      );
      await fetchAndVerifyApk(verified.apkUrl, verified.sizeBytes, verified.sha256);

      verifiedSha = verified.sha256;
      verifiedSize = verified.sizeBytes;
      verifiedCert = verified.signingCertSha256;
    } catch (err) {
      if (err instanceof ReleaseFetchTimeoutError) {
        return jsonResponse(504, { error: "Timed out verifying GitHub release artifacts. Please try again." }, cors);
      }
      if (err instanceof TypeError) {
        return jsonResponse(502, { error: "Unable to reach GitHub release artifacts. Please try again." }, cors);
      }
      const safeErr = err instanceof PayloadTooLargeError
        ? "GitHub update.json exceeds 256 KiB limit."
        : "Failed to verify GitHub release artifacts.";
      return jsonResponse(422, { error: safeErr }, cors);
    }
  }

  const { data: transitioned, error: rpcErr } = await adminClient.rpc("admin_transition_release", {
    p_release_id: validatedReq.releaseId,
    p_action: validatedReq.action,
    p_actor_user_id: userData.user.id,
    p_apk_sha256: verifiedSha,
    p_apk_size_bytes: verifiedSize,
    p_signing_cert_sha256: verifiedCert,
    p_priority: validatedReq.priority,
    p_rollout_percent: validatedReq.rolloutPercent,
    p_available_from: validatedReq.availableFrom,
    p_available_until: validatedReq.availableUntil,
    p_clear_available_until: validatedReq.clearAvailableUntil,
  });

  if (rpcErr) {
    return jsonResponse(400, { error: mapReleaseControlRpcError(rpcErr.message) }, cors);
  }

  return jsonResponse(200, { release: transitioned }, cors);
});
