-- Deployed live via Supabase MCP — see supabase/PROJECT.md.
-- Postgres grants EXECUTE to PUBLIC by default on new functions, which left
-- every admin RPC callable by the anon (unauthenticated) role over the REST
-- API. The internal is_admin_caller()/auth.uid() checks still blocked
-- actual misuse, but there was no reason to leave that surface exposed.

revoke execute on function public.is_admin_caller() from public, anon;
revoke execute on function public.fn_create_referral(text) from public, anon;
revoke execute on function public.fn_claim_device_binding(text) from public, anon;
revoke execute on function public.fn_admin_credit_reward(uuid, numeric, text, text, text, text, text, text) from public, anon;
revoke execute on function public.fn_request_withdrawal(numeric, text) from public, anon;
revoke execute on function public.fn_admin_approve_withdrawal(text) from public, anon;
revoke execute on function public.fn_admin_mark_withdrawal_paid(text) from public, anon;
revoke execute on function public.fn_admin_reject_withdrawal(text, text) from public, anon;
revoke execute on function public.fn_admin_search_users(text) from public, anon;
revoke execute on function public.fn_admin_reset_device_binding(uuid) from public, anon;
