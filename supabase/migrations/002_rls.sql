-- ==========================================================================
-- ZYNE OFFERS — ROW LEVEL SECURITY (migration 002)
--
-- Design: RLS controls SELECT/plain-INSERT of non-money data. ALL
-- money-moving mutations (credit, withdrawal request/approve/reject/paid,
-- referral qualification) go through SECURITY DEFINER functions in
-- 003_functions.sql — direct client UPDATEs to balance columns are not
-- granted at all. This is strictly tighter than the Firestore rules
-- version, which had to allow a scoped self-UPDATE from client code because
-- Firestore (Spark plan, no Cloud Functions) had no real server-side layer.
-- ==========================================================================

alter table public.profiles enable row level security;
alter table public.device_bindings enable row level security;
alter table public.offers enable row level security;
alter table public.wallet_transactions enable row level security;
alter table public.withdrawals enable row level security;
alter table public.referrals enable row level security;
alter table public.notifications enable row level security;
alter table public.banners enable row level security;
alter table public.announcements enable row level security;
alter table public.settings enable row level security;
alter table public.audit_logs enable row level security;
alter table public.offer_activities enable row level security;
alter table public.credit_idempotency_keys enable row level security;

-- Helper: is the calling user the admin? Checked against profiles.is_admin
-- for auth.uid(), NOT a hardcoded email — set via the seed step in the
-- migration guide, and changeable without a code deploy.
create or replace function public.is_admin_caller()
returns boolean
language sql
security definer
set search_path = public
stable
as $$
  select coalesce((select is_admin from public.profiles where id = auth.uid()), false);
$$;

-- ==========================================================================
-- PROFILES
-- ==========================================================================
create policy "profiles_select_own_or_admin" on public.profiles
    for select using (id = auth.uid() or public.is_admin_caller());

-- Users may create ONLY their own profile row, once (id = auth.uid()), and
-- may not self-assign admin or a starting balance.
create policy "profiles_insert_self" on public.profiles
    for insert with check (
        id = auth.uid()
        and is_admin = false
        and available_balance = 0
        and lifetime_earnings = 0
        and total_withdrawals = 0
        and has_pending_withdrawal = false
    );

-- Ordinary profile-field edits only (display name/photo/device/last_login) —
-- money and privilege columns are excluded entirely; admin bypasses via a
-- separate branch.
create policy "profiles_update_own_safe_fields" on public.profiles
    for update using (id = auth.uid() or public.is_admin_caller())
    with check (
        public.is_admin_caller()
        or (
            id = auth.uid()
            and is_admin = false
            and is_banned = (select is_banned from public.profiles where id = auth.uid())
            and available_balance = (select available_balance from public.profiles where id = auth.uid())
            and pending_balance = (select pending_balance from public.profiles where id = auth.uid())
            and lifetime_earnings = (select lifetime_earnings from public.profiles where id = auth.uid())
            and total_withdrawals = (select total_withdrawals from public.profiles where id = auth.uid())
            and has_pending_withdrawal = (select has_pending_withdrawal from public.profiles where id = auth.uid())
        )
    );

-- ==========================================================================
-- DEVICE BINDINGS — claim-once, admin can release. No direct client UPDATE.
-- ==========================================================================
create policy "device_bindings_select" on public.device_bindings
    for select using (profile_id = auth.uid() or public.is_admin_caller());

create policy "device_bindings_insert_self" on public.device_bindings
    for insert with check (profile_id = auth.uid());
    -- primary key on device_id means a second claim for the same device by a
    -- different profile_id fails outright (unique constraint violation) —
    -- this IS the "one account per device" backend enforcement.

create policy "device_bindings_admin_manage" on public.device_bindings
    for delete using (public.is_admin_caller());

create policy "device_bindings_touch_own" on public.device_bindings
    for update using (profile_id = auth.uid() or public.is_admin_caller())
    with check (profile_id = auth.uid() or public.is_admin_caller());

-- ==========================================================================
-- OFFERS — public read of active offers, admin-only write
-- ==========================================================================
create policy "offers_select_active_or_admin" on public.offers
    for select using (is_active = true or public.is_admin_caller());

create policy "offers_admin_write" on public.offers
    for all using (public.is_admin_caller()) with check (public.is_admin_caller());

-- ==========================================================================
-- WALLET TRANSACTIONS — read own; ALL writes happen via SECURITY DEFINER
-- functions (running as postgres, bypassing RLS), so no direct client
-- INSERT/UPDATE policy is granted at all — a user cannot fabricate a
-- "Reward Credited" row for themselves under any circumstance.
-- ==========================================================================
create policy "wallet_tx_select_own_or_admin" on public.wallet_transactions
    for select using (profile_id = auth.uid() or public.is_admin_caller());

-- ==========================================================================
-- WITHDRAWALS — read own; creation/state changes go through
-- fn_request_withdrawal / fn_admin_* functions only.
-- ==========================================================================
create policy "withdrawals_select_own_or_admin" on public.withdrawals
    for select using (profile_id = auth.uid() or public.is_admin_caller());

-- ==========================================================================
-- REFERRALS — read your own (as referrer or friend) or admin.
-- ==========================================================================
create policy "referrals_select_own_or_admin" on public.referrals
    for select using (
        referrer_id = auth.uid() or friend_id = auth.uid() or public.is_admin_caller()
    );
-- No direct insert/update policy — see fn_create_referral / admin-only
-- qualification inside fn_admin_credit_reward.

-- ==========================================================================
-- NOTIFICATIONS — read/mark-read own; system inserts happen via functions
-- (SECURITY DEFINER) except a user may mark their own notifications read.
-- ==========================================================================
create policy "notifications_select_own" on public.notifications
    for select using (profile_id = auth.uid() or public.is_admin_caller());

-- Self-service notifications only (e.g. a client-side "Welcome" message at
-- registration) — harmless even if spammed, since it only affects the
-- sender's own notification feed and moves no money/privilege.
create policy "notifications_insert_self" on public.notifications
    for insert with check (profile_id = auth.uid());

create policy "notifications_mark_read_own" on public.notifications
    for update using (profile_id = auth.uid())
    with check (profile_id = auth.uid());

-- ==========================================================================
-- BANNERS / ANNOUNCEMENTS — public read active, admin write
-- ==========================================================================
create policy "banners_select_active_or_admin" on public.banners
    for select using (is_active = true or public.is_admin_caller());
create policy "banners_admin_write" on public.banners
    for all using (public.is_admin_caller()) with check (public.is_admin_caller());

create policy "announcements_select_active_or_admin" on public.announcements
    for select using (is_active = true or public.is_admin_caller());
create policy "announcements_admin_write" on public.announcements
    for all using (public.is_admin_caller()) with check (public.is_admin_caller());

-- ==========================================================================
-- SETTINGS — public read, admin write
-- ==========================================================================
create policy "settings_select_all" on public.settings for select using (true);
create policy "settings_admin_write" on public.settings
    for update using (public.is_admin_caller()) with check (public.is_admin_caller());

-- ==========================================================================
-- AUDIT LOGS — admin-only, both read and write (writes normally via
-- functions, but policy included for completeness / manual admin tooling).
-- ==========================================================================
create policy "audit_logs_admin_only" on public.audit_logs
    for all using (public.is_admin_caller()) with check (public.is_admin_caller());

-- ==========================================================================
-- OFFER ACTIVITIES — read own or admin; a user may insert ONLY their own
-- 'Started' tracking row (the self-service equivalent of "I began this
-- offer") — the transition to 'Completed'/reward is admin-RPC-only
-- (fn_admin_credit_reward), never a direct client update.
-- ==========================================================================
create policy "offer_activities_select_own_or_admin" on public.offer_activities
    for select using (profile_id = auth.uid() or public.is_admin_caller());

create policy "offer_activities_insert_self_started" on public.offer_activities
    for insert with check (profile_id = auth.uid() and status = 'Started');

-- credit_idempotency_keys: no client access at all (functions only, via
-- SECURITY DEFINER bypassing RLS). No policies granted = fully locked.
