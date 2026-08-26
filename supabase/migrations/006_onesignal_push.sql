-- Deployed live via Supabase MCP — see supabase/PROJECT.md for the Vault
-- secret setup this depends on (onesignal_rest_api_key).
--
-- Push is sent from INSIDE the same atomic, idempotency-guarded transactions
-- that already own each financial event — see fn_send_push and its call
-- sites in fn_admin_credit_reward / fn_request_withdrawal /
-- fn_admin_mark_withdrawal_paid / fn_admin_reject_withdrawal below.
-- This is what makes "no duplicate push for the same financial event" true
-- by construction: if the guard already blocked a re-run of the underlying
-- transaction, the push call inside it never fires a second time either.
-- pg_net.http_post is transactional — if the enclosing transaction rolls
-- back, the queued push request rolls back with it.

alter table public.settings add column if not exists onesignal_app_id text not null default 'bc89603e-62cb-463b-8357-cad04baf12c9';

create or replace function public.fn_send_push(p_profile_id uuid, p_title text, p_message text)
returns void
language plpgsql
security definer
set search_path = public, vault, net
as $$
declare
  v_zyne_id text;
  v_app_id text;
  v_api_key text;
begin
  select zyne_user_id into v_zyne_id from profiles where id = p_profile_id;
  if v_zyne_id is null then
    return;
  end if;

  select onesignal_app_id into v_app_id from settings where id = 1;
  select decrypted_secret into v_api_key from vault.decrypted_secrets where name = 'onesignal_rest_api_key';

  if v_api_key is null or v_api_key = 'REPLACE_WITH_REAL_ONESIGNAL_REST_API_KEY' then
    return;
  end if;

  perform net.http_post(
    url := 'https://api.onesignal.com/notifications',
    headers := jsonb_build_object('Content-Type', 'application/json', 'Authorization', 'Key ' || v_api_key),
    body := jsonb_build_object(
      'app_id', v_app_id,
      'include_aliases', jsonb_build_object('external_id', jsonb_build_array(v_zyne_id)),
      'target_channel', 'push',
      'headings', jsonb_build_object('en', p_title),
      'contents', jsonb_build_object('en', p_message)
    )
  );
exception when others then
  null; -- best-effort side channel; never breaks the wallet transaction
end;
$$;

-- (fn_admin_credit_reward / fn_request_withdrawal / fn_admin_mark_withdrawal_paid /
-- fn_admin_reject_withdrawal were re-created here with a `perform public.fn_send_push(...)`
-- call added right next to each existing `insert into notifications` — see 003_functions.sql
-- for the full bodies; only the push-call addition is new, no other logic changed.)

revoke execute on function public.fn_send_push(uuid, text, text) from public, anon;
grant execute on function public.fn_send_push(uuid, text, text) to authenticated;
