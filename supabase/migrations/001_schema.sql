-- ==========================================================================
-- ZYNE OFFERS — SUPABASE SCHEMA (migration 001)
-- Firebase/Firestore -> Postgres relational mapping.
--
-- Key architectural improvement over the Firestore version: auth.uid() IS
-- the profile's own primary key (profiles.id). Firestore couldn't do this
-- because document IDs there were the human-readable Zyne ID, which forced
-- an awkward uid_map bridge collection. Here there's no bridge needed —
-- zyne_user_id is just a unique display/business column on the same row.
-- ==========================================================================

create extension if not exists "pgcrypto";

-- ==========================================================================
-- PROFILES  (Firestore: users)
-- ==========================================================================
create table public.profiles (
    id                     uuid primary key references auth.users(id) on delete cascade,
    zyne_user_id           text unique not null,
    email                  text unique not null,
    display_name           text not null default '',
    photo_url              text not null default '',
    device_id              text,
    registered_at          timestamptz not null default now(),
    referral_code          text not null,               -- = zyne_user_id, kept as its own column for parity
    referred_by_code       text not null default '',     -- referrer's zyne_user_id, if any
    available_balance      numeric(12,2) not null default 0 check (available_balance >= 0),
    pending_balance        numeric(12,2) not null default 0 check (pending_balance >= 0),
    lifetime_earnings      numeric(12,2) not null default 0 check (lifetime_earnings >= 0),
    total_withdrawals      numeric(12,2) not null default 0 check (total_withdrawals >= 0),
    is_banned              boolean not null default false,
    is_admin               boolean not null default false,
    has_pending_withdrawal boolean not null default false,
    last_login_at          timestamptz not null default now()
);
create index idx_profiles_email on public.profiles (email);
create index idx_profiles_referred_by on public.profiles (referred_by_code);

-- ==========================================================================
-- DEVICE BINDINGS  (Firestore: device_bindings) — "one account per device"
-- ==========================================================================
create table public.device_bindings (
    device_id     text primary key,
    profile_id    uuid not null references public.profiles(id) on delete cascade,
    bound_at      timestamptz not null default now(),
    last_seen_at  timestamptz not null default now()
);
create index idx_device_bindings_profile on public.device_bindings (profile_id);

-- ==========================================================================
-- OFFERS  (Firestore: offers)
-- ==========================================================================
create table public.offers (
    id                 text primary key default ('OFF_' || substr(gen_random_uuid()::text, 1, 12)),
    name               text not null,
    reward_amount      numeric(12,2) not null check (reward_amount >= 0),
    image_url          text not null default '',
    category           text not null default '',
    estimated_minutes  int not null default 0,
    badge              text not null default '',
    description        text not null default '',
    instructions       text not null default '',
    requirements       text not null default '',
    terms              text not null default '',
    external_url       text not null default '',
    youtube_url        text not null default '',
    is_pinned          boolean not null default false,
    is_active          boolean not null default true,
    created_at         timestamptz not null default now()
);
create index idx_offers_active on public.offers (is_active, is_pinned, created_at desc);

-- ==========================================================================
-- WALLET TRANSACTIONS  (Firestore: transactions) — immutable ledger
-- ==========================================================================
create table public.wallet_transactions (
    id                 text primary key default ('TX_' || substr(gen_random_uuid()::text, 1, 12)),
    profile_id         uuid not null references public.profiles(id) on delete cascade,
    type               text not null,  -- 'Reward Credited','Reward Rejected','Withdrawal Requested','Withdrawal Paid','Withdrawal Refund','Referral Bonus','Manual Adjustment'
    amount             numeric(12,2) not null,
    status             text not null default 'Approved',
    note               text not null default '',
    ref_withdrawal_id  text,
    ref_offer_id       text,
    created_at         timestamptz not null default now()
);
create index idx_wallet_tx_profile on public.wallet_transactions (profile_id, created_at desc);

-- ==========================================================================
-- WITHDRAWALS  (Firestore: withdrawals)
-- ==========================================================================
create table public.withdrawals (
    id                 text primary key default ('WD_' || substr(gen_random_uuid()::text, 1, 12)),
    profile_id         uuid not null references public.profiles(id) on delete cascade,
    user_name          text not null default '',
    amount             numeric(12,2) not null check (amount > 0),
    upi_id             text not null,
    status             text not null default 'Pending' check (status in ('Pending','Approved','Paid','Rejected')),
    rejection_reason   text not null default '',
    requested_at       timestamptz not null default now(),
    approved_at        timestamptz,
    paid_at            timestamptz
);
create index idx_withdrawals_profile on public.withdrawals (profile_id, requested_at desc);
create index idx_withdrawals_status on public.withdrawals (status);

alter table public.wallet_transactions
    add constraint fk_wallet_tx_withdrawal foreign key (ref_withdrawal_id) references public.withdrawals(id);

-- ==========================================================================
-- REFERRALS  (Firestore: referrals)
-- friend_id is the PRIMARY KEY, not a generated row id — this is the entire
-- idempotency guarantee. ONE row can ever exist per real referred person,
-- enforced by Postgres itself, not application logic. No amount of retried
-- registrations, duplicate listeners, or reinstalls can ever produce a
-- second referral relationship for the same person.
-- ==========================================================================
create table public.referrals (
    friend_id       uuid primary key references public.profiles(id) on delete cascade,
    referrer_id     uuid not null references public.profiles(id) on delete cascade,
    referral_code   text not null default '',
    offer_id        text not null default '',
    bonus_amount    numeric(12,2) not null default 10.00,
    status          text not null default 'JOINED_PENDING' check (status in ('JOINED_PENDING','COMPLETED_REWARDED')),
    is_qualified    boolean not null default false,
    date_referred   timestamptz not null default now(),
    completed_at    timestamptz,
    constraint no_self_referral check (referrer_id <> friend_id)
);
create index idx_referrals_referrer on public.referrals (referrer_id);

-- ==========================================================================
-- NOTIFICATIONS, BANNERS, ANNOUNCEMENTS, SETTINGS, AUDIT LOGS, OFFER ACTIVITIES
-- ==========================================================================
create table public.notifications (
    id            uuid primary key default gen_random_uuid(),
    profile_id    uuid not null references public.profiles(id) on delete cascade,
    title         text not null,
    message       text not null,
    created_at    timestamptz not null default now(),
    is_read       boolean not null default false,
    type          text not null default 'INFO'
);
create index idx_notifications_profile on public.notifications (profile_id, created_at desc);

create table public.banners (
    id             uuid primary key default gen_random_uuid(),
    title          text not null,
    image_url      text not null default '',
    target_url     text not null default '',
    display_order  int not null default 0,
    is_active      boolean not null default true
);

create table public.announcements (
    id             uuid primary key default gen_random_uuid(),
    content        text not null,
    is_active      boolean not null default true,
    published_at   timestamptz not null default now()
);

create table public.settings (
    id                     int primary key default 1 check (id = 1), -- singleton row
    tracking_url           text not null default 'https://tracking.zyneoffers.com',
    min_withdrawal_amount  numeric(12,2) not null default 50.00,
    referral_bonus_amount  numeric(12,2) not null default 10.00,
    is_maintenance_mode    boolean not null default false,
    telegram_url           text not null default 'https://t.me/zyneoffers_community',
    support_email          text not null default 'support@zyneoffers.com',
    support_phone          text not null default '+91 98765 43210',
    privacy_policy_url     text not null default 'https://zyneoffers.com/privacy',
    terms_of_service_url   text not null default 'https://zyneoffers.com/terms',
    about_text             text not null default 'Zyne Offers is a rewards platform helping users earn real cash by completing brand tasks and offers with instant UPI payouts.',
    help_faq_url           text not null default 'https://zyneoffers.com/help'
);
insert into public.settings (id) values (1);

create table public.audit_logs (
    id            uuid primary key default gen_random_uuid(),
    admin_email   text not null,
    action        text not null,
    details       text not null default '',
    created_at    timestamptz not null default now()
);
create index idx_audit_logs_created on public.audit_logs (created_at desc);

create table public.offer_activities (
    id                     text primary key default ('TRK_' || substr(gen_random_uuid()::text, 1, 12)),
    profile_id             uuid not null references public.profiles(id) on delete cascade,
    offer_id               text not null references public.offers(id),
    offer_name             text not null,
    tracking_id            text not null default '',
    affiliate_url          text not null default '',
    reward                 numeric(12,2) not null default 0,
    status                 text not null default 'Started' check (status in ('Started','Pending','Completed','Rejected')),
    started_at             timestamptz not null default now(),
    completed_at           timestamptz,
    credited_at            timestamptz,
    admin_id               text not null default '',
    completion_reference   text not null default '',
    admin_note             text not null default '',
    -- one credited completion per (profile, offer) — the DB-level idempotency
    -- backstop behind fn_admin_credit_reward's idempotency check.
    unique (profile_id, offer_id, status)
);

-- ==========================================================================
-- IDEMPOTENCY LOG for admin-credit operations (mirrors the Firestore
-- idempotency-key doc pattern from adminCreditRewardAtomic).
-- ==========================================================================
create table public.credit_idempotency_keys (
    idempotency_key  text primary key,
    profile_id       uuid not null references public.profiles(id),
    amount           numeric(12,2) not null,
    created_at       timestamptz not null default now()
);
