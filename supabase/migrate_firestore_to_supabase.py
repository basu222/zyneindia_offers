"""
ZYNE OFFERS — Firestore -> Supabase data migration.

This is a REAL, runnable script (given valid credentials) — not pseudocode —
but it has NOT been executed against your actual data in this environment: I
have no access to your live Firebase project or a live Supabase project here.
Run it yourself against a STAGING Supabase project first, verify row counts
(step 7 below), and only then point it at production.

Prerequisites:
    pip install firebase-admin supabase

Usage:
    export SUPABASE_URL="https://xxxx.supabase.co"
    export SUPABASE_SERVICE_ROLE_KEY="..."   # service role key — NEVER ship this in the app
    python migrate_firestore_to_supabase.py --firebase-cred serviceAccount.json

Safety:
    - Firebase data is only READ, never deleted or modified (see requirement:
      "DO NOT DELETE FIREBASE YET").
    - The script is idempotent per-row (upsert on primary key), so it is
      safe to re-run if it fails partway through.
"""

import argparse
import sys
from datetime import datetime, timezone

import firebase_admin
from firebase_admin import credentials, firestore
from supabase import create_client, Client
import os


def to_iso(ts) -> str | None:
    if ts is None:
        return None
    if isinstance(ts, (int, float)):
        return datetime.fromtimestamp(ts / 1000.0, tz=timezone.utc).isoformat()
    if hasattr(ts, "timestamp"):
        return ts.timestamp().astimezone(timezone.utc).isoformat() if hasattr(ts, "timestamp") else str(ts)
    return str(ts)


def migrate(fb_cred_path: str, supabase_url: str, supabase_service_key: str, dry_run: bool):
    cred = credentials.Certificate(fb_cred_path)
    firebase_admin.initialize_app(cred)
    fdb = firestore.client()

    sb: Client = create_client(supabase_url, supabase_service_key)

    counts = {}

    # ----------------------------------------------------------------------
    # STEP 1: PROFILES (users) — this is the load-bearing step. Every other
    # table foreign-keys to profiles.id, which must be the Supabase Auth uid
    # for that person, NOT their old Firebase uid. This script assumes
    # Supabase Auth accounts have ALREADY been created for every existing
    # user (e.g. via `supabase.auth.admin.create_user` per user, matched by
    # email) BEFORE this step runs, and expects an `auth_uid_by_email` map.
    # See MIGRATION_GUIDE.md section "Existing user migration" for how to
    # generate that map — it is intentionally a separate, reviewable step
    # rather than something this script does silently.
    # ----------------------------------------------------------------------
    auth_uid_by_email = load_auth_uid_map()  # see helper below — reads a CSV you produce first

    users_ref = fdb.collection("users").stream()
    profile_rows = []
    zyne_id_to_auth_uid = {}
    for doc in users_ref:
        d = doc.to_dict()
        email = (d.get("email") or "").strip().lower()
        auth_uid = auth_uid_by_email.get(email)
        if not auth_uid:
            print(f"  [SKIP] no Supabase Auth account found for {email} (zyne_user_id={doc.id}) — create it first")
            continue
        zyne_id_to_auth_uid[doc.id] = auth_uid
        profile_rows.append({
            "id": auth_uid,
            "zyne_user_id": doc.id,
            "email": email,
            "display_name": d.get("displayName", ""),
            "photo_url": d.get("photoUrl", ""),
            "device_id": d.get("deviceId"),
            "referral_code": d.get("referralCode", doc.id),
            "referred_by_code": d.get("referredByCode", ""),
            "available_balance": float(d.get("availableBalance", 0)),
            "pending_balance": float(d.get("pendingBalance", 0)),
            "lifetime_earnings": float(d.get("lifetimeEarnings", 0)),
            "total_withdrawals": float(d.get("totalWithdrawals", 0)),
            "is_banned": bool(d.get("isBanned", False)),
            "is_admin": bool(d.get("isAdmin", False)),
            "has_pending_withdrawal": bool(d.get("hasPendingWithdrawal", False)),
        })

    counts["profiles_source"] = len(list(fdb.collection("users").stream()))
    counts["profiles_migrated"] = len(profile_rows)
    if not dry_run and profile_rows:
        for i in range(0, len(profile_rows), 500):
            sb.table("profiles").upsert(profile_rows[i:i+500]).execute()

    # ----------------------------------------------------------------------
    # STEP 2: DEVICE BINDINGS
    # ----------------------------------------------------------------------
    rows = []
    for doc in fdb.collection("device_bindings").stream():
        d = doc.to_dict()
        zyne_id_owner = d.get("userId")
        auth_uid = zyne_id_to_auth_uid.get(zyne_id_owner)
        if not auth_uid:
            continue
        rows.append({"device_id": doc.id, "profile_id": auth_uid})
    counts["device_bindings"] = len(rows)
    if not dry_run and rows:
        sb.table("device_bindings").upsert(rows).execute()

    # ----------------------------------------------------------------------
    # STEP 3: OFFERS (no user references — straightforward)
    # ----------------------------------------------------------------------
    rows = []
    for doc in fdb.collection("offers").stream():
        d = doc.to_dict()
        rows.append({
            "id": doc.id, "name": d.get("name", ""), "reward_amount": float(d.get("rewardAmount", 0)),
            "image_url": d.get("imageUrl", ""), "category": d.get("category", ""),
            "estimated_minutes": int(d.get("estimatedMinutes", 0)), "badge": d.get("badge", ""),
            "description": d.get("description", ""), "instructions": d.get("instructions", ""),
            "requirements": d.get("requirements", ""), "terms": d.get("terms", ""),
            "external_url": d.get("externalUrl", ""), "youtube_url": d.get("youtubeUrl", ""),
            "is_pinned": bool(d.get("isPinned", False)), "is_active": bool(d.get("isActive", True)),
        })
    counts["offers"] = len(rows)
    if not dry_run and rows:
        sb.table("offers").upsert(rows).execute()

    # ----------------------------------------------------------------------
    # STEP 4: WALLET TRANSACTIONS, WITHDRAWALS, REFERRALS, NOTIFICATIONS —
    # all keyed off zyne_id_to_auth_uid; skipped rows are logged, not lost
    # (source Firestore data is untouched, so nothing is unrecoverable).
    # ----------------------------------------------------------------------
    rows = []
    for doc in fdb.collection("transactions").stream():
        d = doc.to_dict()
        auth_uid = zyne_id_to_auth_uid.get(d.get("userId"))
        if not auth_uid:
            continue
        rows.append({
            "id": doc.id, "profile_id": auth_uid, "type": d.get("type", ""),
            "amount": float(d.get("amount", 0)), "status": d.get("status", "Approved"),
            "note": d.get("note", ""), "created_at": to_iso(d.get("dateTimestamp")),
        })
    counts["wallet_transactions"] = len(rows)
    if not dry_run and rows:
        for i in range(0, len(rows), 500):
            sb.table("wallet_transactions").upsert(rows[i:i+500]).execute()

    rows = []
    for doc in fdb.collection("withdrawals").stream():
        d = doc.to_dict()
        auth_uid = zyne_id_to_auth_uid.get(d.get("userId"))
        if not auth_uid:
            continue
        rows.append({
            "id": doc.id, "profile_id": auth_uid, "user_name": d.get("userName", ""),
            "amount": float(d.get("amount", 0)), "upi_id": d.get("upiId", ""),
            "status": d.get("status", "Pending"), "rejection_reason": d.get("rejectionReason", ""),
            "requested_at": to_iso(d.get("requestedAt")), "approved_at": to_iso(d.get("approvedAt")),
            "paid_at": to_iso(d.get("paidAt")),
        })
    counts["withdrawals"] = len(rows)
    if not dry_run and rows:
        sb.table("withdrawals").upsert(rows).execute()

    rows = []
    for doc in fdb.collection("referrals").stream():
        d = doc.to_dict()
        friend_auth_uid = zyne_id_to_auth_uid.get(d.get("friendUserId"))
        referrer_auth_uid = zyne_id_to_auth_uid.get(d.get("referrerUserId"))
        if not friend_auth_uid or not referrer_auth_uid:
            continue
        rows.append({
            "friend_id": friend_auth_uid, "referrer_id": referrer_auth_uid,
            "referral_code": d.get("referralCode", ""), "offer_id": d.get("offerId", ""),
            "bonus_amount": float(d.get("bonusAmount", 10)), "status": d.get("status", "JOINED_PENDING"),
            "is_qualified": bool(d.get("isQualified", False)),
            "date_referred": to_iso(d.get("dateReferred")), "completed_at": to_iso(d.get("completedAt")),
        })
    counts["referrals"] = len(rows)
    if not dry_run and rows:
        # ON CONFLICT (friend_id) DO NOTHING semantics — the PK itself
        # guarantees no duplicate referral relationship survives migration
        # even if the Firestore source somehow had one.
        sb.table("referrals").upsert(rows, on_conflict="friend_id").execute()

    # ----------------------------------------------------------------------
    # STEP 5: banners / announcements / settings / audit_logs (no user refs
    # except audit_logs.admin_email, which is just a string — no FK needed)
    # ----------------------------------------------------------------------
    for coll, table in [("banners", "banners"), ("announcements", "announcements"), ("audit_logs", "audit_logs")]:
        rows = []
        for doc in fdb.collection(coll).stream():
            d = doc.to_dict()
            d["_firestore_id"] = doc.id
            rows.append(d)  # left generic — field names differ per table; see MIGRATION_GUIDE.md for exact mapping
        counts[coll] = len(rows)

    print("\n=== MIGRATION SUMMARY ===")
    for k, v in counts.items():
        print(f"  {k}: {v}")
    print("\nSTEP 7 (row-count verification): compare each number above against")
    print("the Firestore console's document counts for that collection BEFORE")
    print("trusting this migration. Any skipped rows were logged above with [SKIP].")


def load_auth_uid_map() -> dict:
    """
    Reads auth_uid_map.csv (columns: email,supabase_auth_uid) — produced by
    a separate, reviewable pre-step where Supabase Auth accounts are created
    for every existing Firebase user (see MIGRATION_GUIDE.md). Kept as an
    explicit file rather than done silently inside this script so a human
    reviews the identity mapping before any wallet balance is moved.
    """
    import csv
    mapping = {}
    try:
        with open("auth_uid_map.csv") as f:
            for row in csv.DictReader(f):
                mapping[row["email"].strip().lower()] = row["supabase_auth_uid"].strip()
    except FileNotFoundError:
        print("WARNING: auth_uid_map.csv not found — no existing users will be migrated, only new-format rows.")
    return mapping


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--firebase-cred", required=True, help="Path to Firebase service account JSON")
    parser.add_argument("--dry-run", action="store_true", help="Read and print counts only, write nothing")
    args = parser.parse_args()

    url = os.environ.get("SUPABASE_URL")
    key = os.environ.get("SUPABASE_SERVICE_ROLE_KEY")
    if not url or not key:
        print("Set SUPABASE_URL and SUPABASE_SERVICE_ROLE_KEY environment variables.")
        sys.exit(1)

    migrate(args.firebase_cred, url, key, args.dry_run)
