-- Private Vault V2.1.1 — Reviewable Corrective Hardening (Do Not Apply Live Without Owner Approval)
-- Explicitly enables Row Level Security on internal rate-limiting table `pv_private.feedback_rate_limits`.
-- Because zero policies are granted to `public`, `anon`, or `authenticated`, all direct client access stays denied,
-- while `service_role` / `SECURITY DEFINER` owner functions continue working identically.
begin;

alter table if exists pv_private.feedback_rate_limits enable row level security;

commit;
