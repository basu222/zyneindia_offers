# Live Supabase project for Zyne Offers

- Project name: zyne-offers
- Project ref: reazpwuzdlzgmxlotzkm
- URL: https://reazpwuzdlzgmxlotzkm.supabase.co
- Region: ap-northeast-1
- These are the values now hardcoded in ZyneRepository.kt (anon/publishable key only — never a service_role key).

## OLD projects (not deleted — no tool available to delete them)
- "Zyne" (firnzcinzolaoykdxlnw) — paused, superseded, delete manually via dashboard.
- "Zyne.wallet" (xnbunwwcbrvydyxuixmc) — paused, superseded, delete manually via dashboard.

## OneSignal
- App: "Zyne offers", app_id bc89603e-62cb-463b-8357-cad04baf12c9 (stored in settings.onesignal_app_id — not secret).
- REST API key: stored as a Supabase Vault secret named `onesignal_rest_api_key`, currently a PLACEHOLDER.
  **You must replace it** — get the real key from OneSignal dashboard > Settings > Keys & IDs, then run:
  `select id from vault.decrypted_secrets where name = 'onesignal_rest_api_key';`
  `select vault.update_secret('<id-from-above>', '<real-rest-api-key>');`
  Until this is done, fn_send_push silently no-ops (by design — never breaks the wallet transaction it's called from).

## Cloudflare R2
- Bucket created: `zyne-offers-assets` (region ENAM).
- Public access / custom domain NOT yet enabled — that's a dashboard-only step (Settings > Public Access on the bucket), I have no tool for it.
- No R2 API token has been created or supplied — needed for the upload Edge Function (see EDGE_FUNCTIONS.md).

## Admin account
- profiles.is_admin must be set to true for buddepubasu123@gmail.com — but that profile row doesn't exist until that account signs into the app at least once against THIS project. Run after their first login:
  `update profiles set is_admin = true where email = 'buddepubasu123@gmail.com';`
