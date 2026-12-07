// Voluntary Consent-Based Feedback Submission Edge Function
// Never logs IP or message contents.

import { createClient } from "jsr:@supabase/supabase-js@2";
import { handleSubmitFeedbackRequest, type SubmitFeedbackRpcArgs } from "./handler.ts";

Deno.serve((req: Request) =>
  handleSubmitFeedbackRequest(req, {
    submitRpc: async (supabaseUrl: string, serviceKey: string, args: SubmitFeedbackRpcArgs) => {
      const adminClient = createClient(supabaseUrl, serviceKey, {
        auth: { persistSession: false, autoRefreshToken: false },
      });
      return await adminClient.rpc("submit_verified_feedback", args);
    },
  })
);
