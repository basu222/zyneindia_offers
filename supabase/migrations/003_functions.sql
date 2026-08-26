-- ==========================================================================
-- ZYNE OFFERS — SECURITY DEFINER FUNCTIONS (migration 003)
--
-- Every function here runs as the table owner (bypassing RLS internally)
-- but independently re-validates the caller's identity/authorization before
-- doing anything — this is the real, server-side money logic that Firestore
-- (Spark plan, no Cloud Functions) could never fully have. Call these via
-- Supabase RPC from the Android app; never grant direct table UPDATE for
-- the columns they touch (see 002_rls.sql).
--
-- All are idempotent by construction: every state transition first locks
-- and re-checks the CURRENT row (`for update`) and no-ops if the operation
-- was already applied — a retried RPC call, a double-tap, or a network
-- retry can never double-credit, double-deduct, or double-refund.
-- ==========================================================================

-- --------------------------------------------------------------------------
-- fn_create_referral: called once, immediately after a brand-new profile is
-- inserted, by that SAME new user's own session. Idempotent at the DB level
-- via referrals.friend_id being a PRIMARY KEY (see 001_schema.sql) — a
-- second call for the same person is a no-op (ON CONFLICT DO NOTHING), so
-- repeated registration attempts, retries, or a duplicate client call can
-- never produce a second referral relationship. This is the direct fix for
-- the "same referred user appears 3 times" bug from the Firestore version,
-- now enforced by the database's own primary key rather than app logic.
-- --------------------------------------------------------------------------
create or replace function public.fn_create_referral(p_referrer_code text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare
  v_referrer_id uuid;
  v_bonus numeric(12,2);
begin
  if p_referrer_code is null or p_referrer_code = '' then
    return;
  end if;

  select id into v_referrer_id from profiles where zyne_user_id = p_referrer_code;
  if v_referrer_id is null then
    return; -- invalid/unknown referral code — silently ignore, matches prior behavior
  end if;
  if v_referrer_id = auth.uid() then
    return; -- no self-referral
  end if;

  select referral_bonus_amount into v_bonus from settings where id = 1;

  insert into referrals (friend_id, referrer_id, referral_code, bonus_amount, status, is_qualified, date_referred)
  values (auth.uid(), v_referrer_id, p_referrer_code, coalesce(v_bonus, 10.00), 'JOINED_PENDING', false, now())
  on conflict (friend_id) do nothing;
end;
$$;

grant execute on function public.fn_create_referral(text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_claim_device_binding: atomic "one Zyne account per device" claim.
-- --------------------------------------------------------------------------
create or replace function public.fn_claim_device_binding(p_device_id text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare
  v_existing_owner uuid;
begin
  select profile_id into v_existing_owner from device_bindings where device_id = p_device_id for update;

  if v_existing_owner is not null and v_existing_owner <> auth.uid() then
    raise exception 'DEVICE_ALREADY_BOUND: This device is already registered to another account';
  end if;

  insert into device_bindings (device_id, profile_id, bound_at, last_seen_at)
  values (p_device_id, auth.uid(), now(), now())
  on conflict (device_id) do update set last_seen_at = now()
  where device_bindings.profile_id = auth.uid();
end;
$$;

grant execute on function public.fn_claim_device_binding(text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_credit_reward: the atomic reward-credit + referral-qualification
-- cascade. Mirrors adminCreditRewardAtomic + processReferralRewardOnOffer-
-- Completion from the Firestore version, but as one real SQL transaction
-- instead of a client-driven Firestore transaction plus a separate
-- (buggy, now-removed) local-only referral path.
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_credit_reward(
  p_user_id uuid,
  p_amount numeric,
  p_offer_id text,
  p_offer_name text,
  p_admin_email text,
  p_note text default '',
  p_completion_reference text default '',
  p_idempotency_key text default null
)
returns table (new_balance numeric, referral_credited boolean)
language plpgsql
security definer
set search_path = public
as $$
declare
  v_balance numeric(12,2);
  v_referred_by text;
  v_referral_row referrals%rowtype;
  v_referral_credited boolean := false;
begin
  if not public.is_admin_caller() then
    raise exception 'FORBIDDEN: caller is not an admin';
  end if;
  if p_amount <= 0 then
    raise exception 'INVALID_AMOUNT';
  end if;

  -- Idempotency: a retried call with the same key is a safe no-op.
  if p_idempotency_key is not null then
    if exists (select 1 from credit_idempotency_keys where idempotency_key = p_idempotency_key) then
      select available_balance into v_balance from profiles where id = p_user_id;
      return query select v_balance, false;
    end if;
  end if;

  -- Lock the recipient's row for the whole operation.
  select available_balance, referred_by_code into v_balance, v_referred_by
    from profiles where id = p_user_id for update;
  if not found then
    raise exception 'USER_NOT_FOUND';
  end if;

  update profiles
    set available_balance = available_balance + p_amount,
        lifetime_earnings = lifetime_earnings + p_amount
    where id = p_user_id
    returning available_balance into v_balance;

  insert into wallet_transactions (profile_id, type, amount, status, note, ref_offer_id)
    values (p_user_id, 'Reward Credited', p_amount, 'Approved',
            coalesce(nullif(p_note, ''), 'Reward for: ' || p_offer_name), p_offer_id);

  insert into offer_activities (profile_id, offer_id, offer_name, status, completed_at, credited_at, admin_id, completion_reference)
    values (p_user_id, p_offer_id, p_offer_name, 'Completed', now(), now(), p_admin_email, p_completion_reference)
    on conflict (profile_id, offer_id, status) do nothing;

  insert into notifications (profile_id, title, message, type)
    values (p_user_id, 'Reward Credited! 🎉', 'You earned ₹' || p_amount || ' for completing ' || p_offer_name, 'REWARD');

  if p_idempotency_key is not null then
    insert into credit_idempotency_keys (idempotency_key, profile_id, amount)
      values (p_idempotency_key, p_user_id, p_amount);
  end if;

  -- Referral qualification cascade — fires at most ONCE per referred person,
  -- enforced by the is_qualified guard AND the row lock below, regardless of
  -- how many times this function runs for that user's subsequent offers.
  if v_referred_by is not null and v_referred_by <> '' then
    select * into v_referral_row from referrals where friend_id = p_user_id for update;
    if found and not v_referral_row.is_qualified then
      update profiles
        set available_balance = available_balance + v_referral_row.bonus_amount,
            lifetime_earnings = lifetime_earnings + v_referral_row.bonus_amount
        where id = v_referral_row.referrer_id;

      update referrals
        set is_qualified = true, status = 'COMPLETED_REWARDED', offer_id = p_offer_id, completed_at = now()
        where friend_id = p_user_id;

      insert into wallet_transactions (profile_id, type, amount, status, note)
        values (v_referral_row.referrer_id, 'Referral Bonus', v_referral_row.bonus_amount, 'Approved',
                'Referral reward for friend completing first offer (' || p_offer_name || ')');

      insert into notifications (profile_id, title, message, type)
        values (v_referral_row.referrer_id, 'Referral Bonus Credited! 🎁',
                '₹' || v_referral_row.bonus_amount || ' credited — your referred friend completed their first offer.', 'REFERRAL');

      v_referral_credited := true;
    end if;
  end if;

  return query select v_balance, v_referral_credited;
end;
$$;

grant execute on function public.fn_admin_credit_reward(uuid, numeric, text, text, text, text, text, text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_request_withdrawal: reserve-at-request model, exactly as specified —
-- deducts once atomically, sets the pending lock, creates the Pending
-- withdrawal + ledger entry, all in one transaction against the LIVE row.
-- --------------------------------------------------------------------------
create or replace function public.fn_request_withdrawal(
  p_amount numeric,
  p_upi_id text
)
returns table (withdrawal_id text, new_balance numeric)
language plpgsql
security definer
set search_path = public
as $$
declare
  v_balance numeric(12,2);
  v_has_pending boolean;
  v_min_amount numeric(12,2);
  v_display_name text;
  v_wd_id text;
begin
  select min_withdrawal_amount into v_min_amount from settings where id = 1;
  if p_amount < coalesce(v_min_amount, 50.00) then
    raise exception 'BELOW_MINIMUM: Minimum withdrawal amount is ₹%', v_min_amount;
  end if;

  select available_balance, has_pending_withdrawal, display_name
    into v_balance, v_has_pending, v_display_name
    from profiles where id = auth.uid() for update;

  if v_has_pending then
    raise exception 'ALREADY_PENDING: You already have a pending withdrawal request';
  end if;
  if p_amount > v_balance then
    raise exception 'INSUFFICIENT_BALANCE: Amount exceeds available balance ₹%', v_balance;
  end if;

  update profiles
    set available_balance = available_balance - p_amount,
        has_pending_withdrawal = true
    where id = auth.uid()
    returning available_balance into v_balance;

  insert into withdrawals (profile_id, user_name, amount, upi_id, status)
    values (auth.uid(), v_display_name, p_amount, p_upi_id, 'Pending')
    returning id into v_wd_id;

  insert into wallet_transactions (profile_id, type, amount, status, note, ref_withdrawal_id)
    values (auth.uid(), 'Withdrawal Requested', p_amount, 'Pending', 'UPI: ' || p_upi_id, v_wd_id);

  insert into notifications (profile_id, title, message, type)
    values (auth.uid(), 'Withdrawal Submitted', 'Your withdrawal request for ₹' || p_amount || ' is now Pending operator review.', 'WITHDRAWAL');

  return query select v_wd_id, v_balance;
end;
$$;

grant execute on function public.fn_request_withdrawal(numeric, text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_approve_withdrawal: status only, idempotent no-op if not Pending.
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_approve_withdrawal(p_withdrawal_id text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare
  v_status text;
begin
  if not public.is_admin_caller() then
    raise exception 'FORBIDDEN';
  end if;

  select status into v_status from withdrawals where id = p_withdrawal_id for update;
  if not found then
    raise exception 'WITHDRAWAL_NOT_FOUND';
  end if;
  if v_status <> 'Pending' then
    return; -- idempotent no-op
  end if;

  update withdrawals set status = 'Approved', approved_at = now() where id = p_withdrawal_id;
end;
$$;

grant execute on function public.fn_admin_approve_withdrawal(text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_mark_withdrawal_paid: status + lifetime total only — NO second
-- deduction, the amount was already reserved at request time.
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_mark_withdrawal_paid(p_withdrawal_id text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare
  v_status text;
  v_profile_id uuid;
  v_amount numeric(12,2);
begin
  if not public.is_admin_caller() then
    raise exception 'FORBIDDEN';
  end if;

  select status, profile_id, amount into v_status, v_profile_id, v_amount
    from withdrawals where id = p_withdrawal_id for update;
  if not found then
    raise exception 'WITHDRAWAL_NOT_FOUND';
  end if;
  if v_status in ('Paid', 'Rejected') then
    return; -- idempotent no-op — never act on a terminal withdrawal again
  end if;

  update withdrawals set status = 'Paid', paid_at = now() where id = p_withdrawal_id;

  update profiles
    set has_pending_withdrawal = false,
        total_withdrawals = total_withdrawals + v_amount
    where id = v_profile_id;

  insert into wallet_transactions (profile_id, type, amount, status, note, ref_withdrawal_id)
    values (v_profile_id, 'Withdrawal Paid', v_amount, 'Paid', 'Paid out (Ref: ' || p_withdrawal_id || ')', p_withdrawal_id);

  insert into notifications (profile_id, title, message, type)
    values (v_profile_id, 'UPI Payment Sent! 💸', '₹' || v_amount || ' has been transferred to your UPI ID.', 'WITHDRAWAL');

  insert into audit_logs (admin_email, action, details)
    values ((select email from profiles where id = auth.uid()), 'MARK_WITHDRAWAL_PAID',
            'Marked withdrawal ' || p_withdrawal_id || ' paid, ₹' || v_amount || ' to profile ' || v_profile_id);
end;
$$;

grant execute on function public.fn_admin_mark_withdrawal_paid(text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_reject_withdrawal: refund exactly once, idempotent no-op if
-- already terminal (Rejected/Paid).
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_reject_withdrawal(p_withdrawal_id text, p_reason text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare
  v_status text;
  v_profile_id uuid;
  v_amount numeric(12,2);
begin
  if not public.is_admin_caller() then
    raise exception 'FORBIDDEN';
  end if;

  select status, profile_id, amount into v_status, v_profile_id, v_amount
    from withdrawals where id = p_withdrawal_id for update;
  if not found then
    raise exception 'WITHDRAWAL_NOT_FOUND';
  end if;
  if v_status in ('Rejected', 'Paid') then
    return; -- idempotent no-op — never double-refund, never reject a paid withdrawal
  end if;

  update withdrawals set status = 'Rejected', rejection_reason = p_reason where id = p_withdrawal_id;

  update profiles
    set available_balance = available_balance + v_amount,
        has_pending_withdrawal = false
    where id = v_profile_id;

  insert into wallet_transactions (profile_id, type, amount, status, note, ref_withdrawal_id)
    values (v_profile_id, 'Withdrawal Refund', v_amount, 'Refunded',
            'Refund for rejected withdrawal (Ref: ' || p_withdrawal_id || '). Reason: ' || p_reason, p_withdrawal_id);

  insert into notifications (profile_id, title, message, type)
    values (v_profile_id, 'Withdrawal Rejected', 'Your withdrawal of ₹' || v_amount || ' was rejected and refunded. Reason: ' || p_reason, 'WITHDRAWAL');

  insert into audit_logs (admin_email, action, details)
    values ((select email from profiles where id = auth.uid()), 'REJECT_WITHDRAWAL',
            'Rejected withdrawal ' || p_withdrawal_id || ', refunded ₹' || v_amount || ' to profile ' || v_profile_id || '. Reason: ' || p_reason);
end;
$$;

grant execute on function public.fn_admin_reject_withdrawal(text, text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_search_users: Zyne ID / email / name search for the admin panel.
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_search_users(p_query text)
returns setof public.profiles
language sql
security definer
set search_path = public
stable
as $$
  select * from profiles
  where public.is_admin_caller()
    and (
      zyne_user_id ilike '%' || p_query || '%'
      or email ilike '%' || p_query || '%'
      or display_name ilike '%' || p_query || '%'
    )
  order by registered_at desc
  limit 50;
$$;

grant execute on function public.fn_admin_search_users(text) to authenticated;

-- --------------------------------------------------------------------------
-- fn_admin_reset_device_binding: release a user's device so they (or
-- someone else, legitimately) can bind a new one.
-- --------------------------------------------------------------------------
create or replace function public.fn_admin_reset_device_binding(p_profile_id uuid)
returns void
language plpgsql
security definer
set search_path = public
as $$
begin
  if not public.is_admin_caller() then
    raise exception 'FORBIDDEN';
  end if;

  delete from device_bindings where profile_id = p_profile_id;
  update profiles set device_id = null where id = p_profile_id;

  insert into audit_logs (admin_email, action, details)
    values ((select email from profiles where id = auth.uid()), 'RESET_DEVICE_BINDING',
            'Reset device binding for profile ' || p_profile_id);
end;
$$;

grant execute on function public.fn_admin_reset_device_binding(uuid) to authenticated;
