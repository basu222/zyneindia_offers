# Zyne Offers — Firebase → Supabase Migration Guide

## 1. Apply the schema
Run in order against your Supabase project (SQL Editor or `supabase db push`):
```
supabase/migrations/001_schema.sql
supabase/migrations/002_rls.sql
supabase/migrations/003_functions.sql
```
Then promote your existing admin account:
```sql
update profiles set is_admin = true where email = 'buddepubasu123@gmail.com';
```
(after that account exists as a profile row — see step 3).

## 2. Google Sign-In → Supabase Auth configuration
1. Supabase Dashboard → Authentication → Providers → Google → enable it.
2. Enter the **same Web Client ID** already used in `google-services.json` (the `client_type: 3` OAuth client) — Supabase needs this to verify the ID token Android already obtains via Google Identity Services. No change to how the Android app gets the Google ID token; only where it's redeemed changes (Firebase → Supabase).
3. No client secret needed for the native-Android ID-token flow (`signInWith(IDToken)`), only for the web OAuth-redirect flow, which this app doesn't use.

## 3. Existing user migration (identity)
This is the one step I deliberately did **not** automate, because it moves real accounts and real money — it should be reviewed by a person, not run silently:
1. For every existing Firebase user, create a matching Supabase Auth user: `supabase.auth.admin.create_user({ email, email_confirm: true })` via the Admin API (service-role key, run from a trusted machine — never the Android app).
2. Record `email → new Supabase auth uid` in `auth_uid_map.csv`.
3. Run `migrate_firestore_to_supabase.py --dry-run` first, check the printed row counts against Firestore's actual document counts.
4. Run it for real, then check counts again.

Existing users log in with the **same Google account** they always used — Supabase resolves it to the same profile via the email match already built into `auth_uid_map.csv`, so no new account is created for them and their `zyne_user_id` is preserved exactly.

## 4. Rollback strategy
Firebase is left completely untouched — nothing is deleted, nothing is disabled. Rollback is: point the app's build variant/flag back at `FirebaseManager` instead of `SupabaseManager` (once that toggle exists — see "Remaining work" in the final report) and redeploy. Firestore data has been continuously receiving writes from the old code path the whole time it wasn't switched off, so nothing is lost by rolling back.

## 5. RLS summary
Every table has RLS enabled. Users can only `select` their own rows (or rows where they're a party, e.g. referrals). No client-side `update`/`insert` is granted on any balance-bearing column anywhere — every money-moving state change goes through a `SECURITY DEFINER` function that independently re-checks `auth.uid()` / `is_admin_caller()` before doing anything, and every one of those functions is idempotent (locks the row, checks current status, no-ops if already applied).
