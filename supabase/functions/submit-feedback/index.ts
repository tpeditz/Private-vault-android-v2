// Voluntary Consent-Based Feedback Submission Edge Function
// Intentionally un-deployed pending independent security review. Never logs IP or message contents.

import { createClient } from "jsr:@supabase/supabase-js@2";
import {
  MAX_FEEDBACK_BODY_BYTES,
  PayloadTooLargeError,
  extractClientRateLimitKey,
  parseBoundedJsonBody,
  resolveFeedbackCors,
  validateFeedbackInput,
} from "../_shared/releaseValidation.ts";

function jsonResponse(status: number, body: unknown, cors: HeadersInit): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      ...cors,
      "Content-Type": "application/json; charset=utf-8",
    },
  });
}

async function sha256Hex(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

Deno.serve(async (req: Request) => {
  const corsResolution = resolveFeedbackCors(req.headers.get("origin"));
  const cors = corsResolution.headers;
  if (!corsResolution.allowed) {
    return jsonResponse(403, { error: "Origin not permitted." }, cors);
  }
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "POST") return jsonResponse(405, { error: "Method not allowed" }, cors);

  const supabaseUrl = Deno.env.get("SUPABASE_URL");
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const pepper = Deno.env.get("FEEDBACK_RATE_PEPPER")?.trim() ?? "";
  if (!supabaseUrl || !serviceKey || !pepper) {
    return jsonResponse(503, { error: "Feedback service unavailable." }, cors);
  }

  let parsedBody: unknown;
  try {
    parsedBody = await parseBoundedJsonBody(req, MAX_FEEDBACK_BODY_BYTES);
  } catch (err) {
    if (err instanceof PayloadTooLargeError) {
      return jsonResponse(413, { error: err.message }, cors);
    }
    return jsonResponse(400, { error: "Invalid JSON payload." }, cors);
  }

  let cleanInput;
  try {
    cleanInput = validateFeedbackInput(parsedBody);
  } catch (err) {
    return jsonResponse(
      400,
      { error: err instanceof Error ? err.message : "Invalid feedback payload." },
      cors,
    );
  }

  const clientIpKey = extractClientRateLimitKey(req.headers);
  const rateBucket = await sha256Hex(`${pepper}:${clientIpKey}`);

  const adminClient = createClient(supabaseUrl, serviceKey, {
    auth: { persistSession: false, autoRefreshToken: false },
  });

  const { data, error } = await adminClient.rpc("submit_verified_feedback", {
    p_category: cleanInput.category,
    p_message: cleanInput.message,
    p_contact: cleanInput.contact,
    p_app_version: cleanInput.app_version,
    p_consent: cleanInput.consent,
    p_rate_bucket: rateBucket,
  });

  if (error) {
    const msg = error.message ?? "";
    if (msg.includes("disabled")) {
      return jsonResponse(403, { error: "Feedback submission is currently disabled." }, cors);
    }
    if (msg.includes("Rate limit")) {
      return jsonResponse(429, { error: "Too many feedback messages sent recently. Please try again later." }, cors);
    }
    return jsonResponse(400, { error: "Could not accept feedback submission." }, cors);
  }

  return jsonResponse(201, { accepted: true, feedback_id: data }, cors);
});
