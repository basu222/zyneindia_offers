package com.example.data.supabase

import android.util.Log
import com.example.data.local.AnnouncementEntity
import com.example.data.local.AuditLogEntity
import com.example.data.local.BannerEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.OfferEntity
import com.example.data.local.ReferralEntity
import com.example.data.local.SettingsEntity
import com.example.data.local.TransactionEntity
import com.example.data.local.UserEntity
import com.example.data.local.WithdrawalEntity
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.Google
import io.github.jan.supabase.auth.providers.builtin.IDToken
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * ==========================================================================
 * ZYNE OFFERS — SUPABASE BACKEND CLIENT  (replaces FirebaseManager)
 *
 * DESIGN NOTE ON IDs: Postgres foreign keys everywhere are the Supabase Auth
 * UUID (profiles.id = auth.uid()). But Room's local cache — and every screen
 * in the app — is built around the human-readable Zyne ID string
 * (UserEntity.userId = "ZY000001") as the join key across Transaction/
 * Withdrawal/Referral/Notification/OfferActivity entities, and changing that
 * would mean touching the UI layer, which was explicitly off-limits.
 *
 * So this class's PUBLIC methods speak Zyne IDs — the exact shape
 * ZyneRepository/Room already expect — and resolve to/from the Postgres UUID
 * internally (via embedded Postgrest selects that join `profiles`, so it's
 * one round trip, not N+1 lookups). This is the only place in the app that
 * needs to know both ID schemes exist.
 * ==========================================================================
 */
class SupabaseManager(
    supabaseUrl: String,
    supabaseAnonKey: String
) {
    companion object {
        private const val TAG = "SupabaseManager"
    }

    val client: SupabaseClient = createSupabaseClient(
        supabaseUrl = supabaseUrl,
        supabaseKey = supabaseAnonKey
    ) {
        install(Auth)
        install(Postgrest)
        install(Realtime)
    }

    // Small in-memory cache: zyneUserId -> auth uuid. Safe to cache since a
    // profile's uuid never changes once created; avoids a lookup round trip
    // on every single call.
    private val zyneToUuid = HashMap<String, String>()
    private val uuidToZyne = HashMap<String, String>()
    private val idCacheMutex = Mutex()

    private suspend fun resolveUuid(zyneUserId: String): String? = idCacheMutex.withLock {
        zyneToUuid[zyneUserId]?.let { return@withLock it }
        val row = try {
            client.postgrest.from("profiles").select(Columns.list("id", "zyne_user_id")) {
                filter { eq("zyne_user_id", zyneUserId) }
            }.decodeSingleOrNull<IdPair>()
        } catch (e: Exception) { null }
        if (row != null) {
            zyneToUuid[row.zyne_user_id] = row.id
            uuidToZyne[row.id] = row.zyne_user_id
            row.id
        } else null
    }

    private fun cacheIdPair(uuid: String, zyneUserId: String) {
        zyneToUuid[zyneUserId] = uuid
        uuidToZyne[uuid] = zyneUserId
    }

    @Serializable
    private data class IdPair(val id: String, val zyne_user_id: String)

    // ======================================================================
    // AUTH — Google Sign-In -> Supabase Auth
    // ======================================================================

    suspend fun signInWithGoogleIdToken(idToken: String, rawNonce: String? = null): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                client.auth.signInWith(IDToken) {
                    this.idToken = idToken
                    this.provider = Google
                    if (rawNonce != null) this.nonce = rawNonce
                }
                val uid = client.auth.currentUserOrNull()?.id
                    ?: return@withContext Result.failure(Exception("Supabase sign-in succeeded but no session user was returned"))
                Result.success(uid)
            } catch (e: Exception) {
                Log.e(TAG, "signInWithGoogleIdToken failed: ${e.message}", e)
                Result.failure(e)
            }
        }

    fun getCurrentAuthUserId(): String? = client.auth.currentUserOrNull()?.id
    fun getCurrentAuthEmail(): String? = client.auth.currentUserOrNull()?.email
    fun hasActiveSession(): Boolean = client.auth.currentUserOrNull() != null

    suspend fun restoreSession(): Boolean = withContext(Dispatchers.IO) {
        try {
            client.auth.awaitInitialization()
            client.auth.currentUserOrNull() != null
        } catch (e: Exception) {
            Log.w(TAG, "restoreSession: ${e.message}"); false
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        try {
            client.auth.signOut()
            zyneToUuid.clear(); uuidToZyne.clear()
        } catch (e: Exception) { Log.w(TAG, "signOut: ${e.message}") }
    }

    // ======================================================================
    // PROFILE  (Firestore: users)
    // ======================================================================

    @Serializable
    private data class ProfileRow(
        val id: String,
        val zyne_user_id: String,
        val email: String,
        val display_name: String = "",
        val photo_url: String = "",
        val device_id: String? = null,
        val referral_code: String = "",
        val referred_by_code: String = "",
        val available_balance: Double = 0.0,
        val pending_balance: Double = 0.0,
        val lifetime_earnings: Double = 0.0,
        val total_withdrawals: Double = 0.0,
        val is_banned: Boolean = false,
        val is_admin: Boolean = false,
        val has_pending_withdrawal: Boolean = false
    )

    private fun ProfileRow.toUserEntity() = UserEntity(
        userId = zyne_user_id, email = email, displayName = display_name, photoUrl = photo_url,
        deviceId = device_id ?: "", referralCode = referral_code, referredByCode = referred_by_code,
        availableBalance = available_balance, pendingBalance = pending_balance,
        lifetimeEarnings = lifetime_earnings, totalWithdrawals = total_withdrawals,
        isBanned = is_banned, isAdmin = is_admin, hasPendingWithdrawal = has_pending_withdrawal
    )

    suspend fun fetchProfileByAuthId(authUserId: String): UserEntity? = withContext(Dispatchers.IO) {
        try {
            val row = client.postgrest.from("profiles").select {
                filter { eq("id", authUserId) }
            }.decodeSingleOrNull<ProfileRow>()
            row?.let { cacheIdPair(it.id, it.zyne_user_id) }
            row?.toUserEntity()
        } catch (e: Exception) { Log.w(TAG, "fetchProfileByAuthId: ${e.message}"); null }
    }

    /** Resolves the CURRENTLY signed-in Supabase Auth user's own profile — the primary login-time lookup. */
    suspend fun fetchOwnProfile(): UserEntity? {
        val authId = getCurrentAuthUserId() ?: return null
        return fetchProfileByAuthId(authId)
    }

    suspend fun fetchProfileByEmail(email: String): UserEntity? = withContext(Dispatchers.IO) {
        try {
            val row = client.postgrest.from("profiles").select {
                filter { eq("email", email.trim().lowercase()) }
            }.decodeSingleOrNull<ProfileRow>()
            row?.let { cacheIdPair(it.id, it.zyne_user_id) }
            row?.toUserEntity()
        } catch (e: Exception) { Log.w(TAG, "fetchProfileByEmail: ${e.message}"); null }
    }

    suspend fun fetchProfileByZyneId(zyneUserId: String): UserEntity? = withContext(Dispatchers.IO) {
        try {
            val row = client.postgrest.from("profiles").select {
                filter { eq("zyne_user_id", zyneUserId) }
            }.decodeSingleOrNull<ProfileRow>()
            row?.let { cacheIdPair(it.id, it.zyne_user_id) }
            row?.toUserEntity()
        } catch (e: Exception) { null }
    }

    suspend fun fetchAllProfiles(): List<UserEntity> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("profiles").select().decodeList<ProfileRow>().map {
                cacheIdPair(it.id, it.zyne_user_id); it.toUserEntity()
            }
        } catch (e: Exception) { Log.w(TAG, "fetchAllProfiles: ${e.message}"); emptyList() }
    }

    suspend fun adminSearchUsers(query: String): List<UserEntity> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.rpc("fn_admin_search_users", buildJsonObject { put("p_query", query) })
                .decodeList<ProfileRow>().map { cacheIdPair(it.id, it.zyne_user_id); it.toUserEntity() }
        } catch (e: Exception) { Log.w(TAG, "adminSearchUsers: ${e.message}"); emptyList() }
    }

    /** First-time registration — plain insert, gated by RLS's profiles_insert_self policy (see 002_rls.sql). */
    suspend fun createProfile(
        zyneUserId: String, email: String, displayName: String, photoUrl: String,
        deviceId: String, referredByCode: String
    ): Result<UserEntity> = withContext(Dispatchers.IO) {
        try {
            val authId = getCurrentAuthUserId() ?: return@withContext Result.failure(Exception("No Supabase Auth session"))
            val row = ProfileRow(
                id = authId, zyne_user_id = zyneUserId, email = email.trim().lowercase(),
                display_name = displayName, photo_url = photoUrl, device_id = deviceId,
                referral_code = zyneUserId, referred_by_code = referredByCode
            )
            client.postgrest.from("profiles").insert(row)
            cacheIdPair(authId, zyneUserId)

            if (referredByCode.isNotBlank()) {
                client.postgrest.rpc("fn_create_referral", buildJsonObject { put("p_referrer_code", referredByCode) })
            }
            Result.success(row.toUserEntity())
        } catch (e: Exception) {
            Log.e(TAG, "createProfile failed: ${e.message}", e); Result.failure(e)
        }
    }

    suspend fun updateProfileBasicFields(displayName: String, photoUrl: String, deviceId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val authId = getCurrentAuthUserId() ?: return@withContext Result.failure(Exception("No session"))
                client.postgrest.from("profiles").update({
                    set("display_name", displayName); set("photo_url", photoUrl); set("device_id", deviceId)
                }) { filter { eq("id", authId) } }
                Result.success(Unit)
            } catch (e: Exception) { Result.failure(e) }
        }

    suspend fun setUserBanned(zyneUserId: String, banned: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("profiles").update({ set("is_banned", banned) }) {
                filter { eq("zyne_user_id", zyneUserId) }
            }
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    // ======================================================================
    // DEVICE BINDING
    // ======================================================================

    suspend fun claimDeviceBinding(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.rpc("fn_claim_device_binding", buildJsonObject { put("p_device_id", deviceId) })
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "claimDeviceBinding failed: ${e.message}", e); Result.failure(e)
        }
    }

    suspend fun adminResetDeviceBinding(zyneUserId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: return@withContext Result.failure(Exception("User not found"))
            client.postgrest.rpc("fn_admin_reset_device_binding", buildJsonObject { put("p_profile_id", uuid) })
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    // ======================================================================
    // WALLET — admin credit via SECURITY DEFINER RPC. No client arithmetic.
    // ======================================================================

    @Serializable
    private data class CreditRewardResult(val new_balance: Double, val referral_credited: Boolean)

    suspend fun adminCreditReward(
        zyneUserId: String, amount: Double, offerId: String, offerName: String,
        adminEmail: String, note: String = "", completionReference: String = "",
        idempotencyKey: String = UUID.randomUUID().toString()
    ): Result<Double> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: return@withContext Result.failure(Exception("User not found: $zyneUserId"))
            val result = client.postgrest.rpc("fn_admin_credit_reward", buildJsonObject {
                put("p_user_id", uuid); put("p_amount", amount); put("p_offer_id", offerId)
                put("p_offer_name", offerName); put("p_admin_email", adminEmail); put("p_note", note)
                put("p_completion_reference", completionReference); put("p_idempotency_key", idempotencyKey)
            }).decodeSingle<CreditRewardResult>()
            Result.success(result.new_balance)
        } catch (e: Exception) {
            Log.e(TAG, "adminCreditReward failed: ${e.message}", e); Result.failure(e)
        }
    }

    // ======================================================================
    // WITHDRAWALS — reserve-at-request state machine.
    // ======================================================================

    @Serializable
    private data class WithdrawalRow(
        val id: String, val profile_id: String, val user_name: String = "", val amount: Double,
        val upi_id: String, val status: String, val rejection_reason: String = "",
        val requested_at: String, val approved_at: String? = null, val paid_at: String? = null
    )

    @Serializable
    private data class WithdrawalWithProfile(
        val id: String, val profile_id: String, val user_name: String = "", val amount: Double,
        val upi_id: String, val status: String, val rejection_reason: String = "",
        val requested_at: String, val approved_at: String? = null, val paid_at: String? = null,
        val profiles: IdPair? = null
    )

    @Serializable
    private data class RequestWithdrawalResult(val withdrawal_id: String, val new_balance: Double)

    suspend fun requestWithdrawal(amount: Double, upiId: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val result = client.postgrest.rpc("fn_request_withdrawal", buildJsonObject {
                put("p_amount", amount); put("p_upi_id", upiId)
            }).decodeSingle<RequestWithdrawalResult>()
            Result.success(result.withdrawal_id)
        } catch (e: Exception) {
            Log.e(TAG, "requestWithdrawal failed: ${e.message}", e); Result.failure(e)
        }
    }

    suspend fun adminApproveWithdrawal(withdrawalId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.rpc("fn_admin_approve_withdrawal", buildJsonObject { put("p_withdrawal_id", withdrawalId) })
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun adminMarkWithdrawalPaid(withdrawalId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.rpc("fn_admin_mark_withdrawal_paid", buildJsonObject { put("p_withdrawal_id", withdrawalId) })
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun adminRejectWithdrawal(withdrawalId: String, reason: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.rpc("fn_admin_reject_withdrawal", buildJsonObject {
                put("p_withdrawal_id", withdrawalId); put("p_reason", reason)
            })
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchWithdrawalsForUser(zyneUserId: String): List<WithdrawalEntity> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: return@withContext emptyList()
            client.postgrest.from("withdrawals").select { filter { eq("profile_id", uuid) } }
                .decodeList<WithdrawalRow>().map { it.toEntity(zyneUserId) }
        } catch (e: Exception) { Log.w(TAG, "fetchWithdrawalsForUser: ${e.message}"); emptyList() }
    }

    /** Admin view: every withdrawal, with the owner's Zyne ID resolved in one embedded-select round trip. */
    suspend fun fetchAllWithdrawals(): List<WithdrawalEntity> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("withdrawals")
                .select(Columns.raw("*, profiles(id, zyne_user_id)"))
                .decodeList<WithdrawalWithProfile>()
                .map { row ->
                    row.profiles?.let { cacheIdPair(it.id, it.zyne_user_id) }
                    WithdrawalEntity(
                        id = row.id, userId = row.profiles?.zyne_user_id ?: row.profile_id,
                        userName = row.user_name, amount = row.amount, upiId = row.upi_id,
                        status = row.status, rejectionReason = row.rejection_reason,
                        requestedAt = 0L, approvedAt = 0L, paidAt = 0L
                    )
                }
        } catch (e: Exception) { Log.w(TAG, "fetchAllWithdrawals: ${e.message}"); emptyList() }
    }

    private fun WithdrawalRow.toEntity(zyneUserId: String) = WithdrawalEntity(
        id = id, userId = zyneUserId, userName = user_name, amount = amount, upiId = upi_id,
        status = status, rejectionReason = rejection_reason, requestedAt = 0L, approvedAt = 0L, paidAt = 0L
    )

    // ======================================================================
    // REFERRALS — read-only from the client; qualification is admin-RPC-only.
    // ======================================================================

    @Serializable
    private data class ReferralWithProfiles(
        val friend_id: String, val referrer_id: String, val referral_code: String = "",
        val offer_id: String = "", val bonus_amount: Double = 10.0, val status: String = "JOINED_PENDING",
        val is_qualified: Boolean = false, val date_referred: String, val completed_at: String? = null,
        val friend: IdPairWithName? = null,
        val referrer: IdPairWithName? = null
    )

    @Serializable
    private data class IdPairWithName(val id: String, val zyne_user_id: String, val display_name: String = "")

    suspend fun fetchReferralsForReferrer(referrerZyneId: String): List<ReferralEntity> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(referrerZyneId) ?: return@withContext emptyList()
            client.postgrest.from("referrals")
                .select(Columns.raw(
                    "*, friend:profiles!referrals_friend_id_fkey(id, zyne_user_id, display_name), " +
                        "referrer:profiles!referrals_referrer_id_fkey(id, zyne_user_id, display_name)"
                )) {
                    filter { eq("referrer_id", uuid) }
                }
                .decodeList<ReferralWithProfiles>()
                .map { it.toEntity() }
        } catch (e: Exception) { Log.w(TAG, "fetchReferralsForReferrer: ${e.message}"); emptyList() }
    }

    suspend fun fetchAllReferrals(): List<ReferralEntity> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("referrals")
                .select(Columns.raw(
                    "*, friend:profiles!referrals_friend_id_fkey(id, zyne_user_id, display_name), " +
                        "referrer:profiles!referrals_referrer_id_fkey(id, zyne_user_id, display_name)"
                ))
                .decodeList<ReferralWithProfiles>()
                .map { it.toEntity() }
        } catch (e: Exception) { Log.w(TAG, "fetchAllReferrals: ${e.message}"); emptyList() }
    }

    private fun ReferralWithProfiles.toEntity(): ReferralEntity {
        friend?.let { cacheIdPair(it.id, it.zyne_user_id) }
        referrer?.let { cacheIdPair(it.id, it.zyne_user_id) }
        val friendZyneId = friend?.zyne_user_id ?: friend_id
        val referrerZyneId = referrer?.zyne_user_id ?: uuidToZyne[referrer_id] ?: referrer_id
        return ReferralEntity(
            id = friend_id, // friend_id IS the DB primary key -> keep as the Room id too, preserves the same idempotency guarantee
            referrerUserId = referrerZyneId,
            friendUserId = friendZyneId,
            friendAuthUid = friend_id,
            friendDisplayName = friend?.display_name ?: "",
            referralCode = referral_code, offerId = offer_id, bonusAmount = bonus_amount,
            status = status, isQualified = is_qualified
        )
    }

    // ======================================================================
    // OFFERS — straightforward CRUD; RLS gates writes to admin only.
    // ======================================================================

    suspend fun fetchActiveOffers(): List<OfferEntity> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("offers").select { filter { eq("is_active", true) } }.decodeList() }
        catch (e: Exception) { emptyList() }
    }

    suspend fun fetchAllOffers(): List<OfferEntity> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("offers").select().decodeList() } catch (e: Exception) { emptyList() }
    }

    suspend fun saveOffer(offer: OfferEntity): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("offers").upsert(offer); Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun deleteOffer(offerId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("offers").delete { filter { eq("id", offerId) } }; Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    // ======================================================================
    // BANNERS / ANNOUNCEMENTS / SETTINGS / NOTIFICATIONS / AUDIT LOGS
    // ======================================================================

    suspend fun fetchActiveBanners(): List<BannerEntity> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("banners").select { filter { eq("is_active", true) } }.decodeList() }
        catch (e: Exception) { emptyList() }
    }

    suspend fun fetchAllBanners(): List<BannerEntity> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("banners").select().decodeList() } catch (e: Exception) { emptyList() }
    }

    suspend fun saveBanner(banner: BannerEntity): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("banners").upsert(banner); Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun deleteBanner(bannerId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("banners").delete { filter { eq("id", bannerId) } }; Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchActiveAnnouncement(): AnnouncementEntity? = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("announcements").select { filter { eq("is_active", true) } }
                .decodeSingleOrNull()
        } catch (e: Exception) { null }
    }

    suspend fun saveAnnouncement(announcement: AnnouncementEntity): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("announcements").upsert(announcement); Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchSettings(): SettingsEntity = withContext(Dispatchers.IO) {
        try { client.postgrest.from("settings").select { filter { eq("id", 1) } }.decodeSingle() }
        catch (e: Exception) { SettingsEntity() }
    }

    suspend fun updateSettings(settings: SettingsEntity): Result<Unit> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("settings").upsert(settings); Result.success(Unit) }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchNotifications(zyneUserId: String): List<NotificationEntity> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: return@withContext emptyList()
            client.postgrest.from("notifications").select { filter { eq("profile_id", uuid) } }.decodeList()
        } catch (e: Exception) { emptyList() }
    }

    /** Self-service insert only (see notifications_insert_self RLS policy) — e.g. a client-side welcome message. */
    suspend fun saveOwnNotification(zyneUserId: String, title: String, message: String, type: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val uuid = resolveUuid(zyneUserId) ?: getCurrentAuthUserId()
                    ?: return@withContext Result.failure(Exception("User not resolved"))
                client.postgrest.from("notifications").insert(buildJsonObject {
                    put("profile_id", uuid); put("title", title); put("message", message); put("type", type)
                })
                Result.success(Unit)
            } catch (e: Exception) { Result.failure(e) }
        }

    suspend fun markNotificationRead(notificationId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            client.postgrest.from("notifications").update({ set("is_read", true) }) {
                filter { eq("id", notificationId) }
            }
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchTransactionsForUser(zyneUserId: String): List<TransactionEntity> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: return@withContext emptyList()
            client.postgrest.from("wallet_transactions")
                .select { filter { eq("profile_id", uuid) }; order("created_at", io.github.jan.supabase.postgrest.query.Order.DESCENDING) }
                .decodeList<TxRow>().map { it.toEntity(zyneUserId) }
        } catch (e: Exception) { Log.w(TAG, "fetchTransactionsForUser: ${e.message}"); emptyList() }
    }

    @Serializable
    private data class TxRow(
        val id: String, val profile_id: String, val type: String, val amount: Double,
        val status: String = "Approved", val note: String = "", val created_at: String
    )

    private fun TxRow.toEntity(zyneUserId: String) = TransactionEntity(
        id = id, userId = zyneUserId, type = type, amount = amount, status = status, note = note
    )

    /**
     * Records that a user started an offer (tracking only — no reward moves
     * here). RLS (offer_activities_insert_self, 002_rls.sql) only allows a
     * user to insert their OWN row with status = 'Started'; the transition
     * to 'Completed'/reward credit only ever happens inside
     * fn_admin_credit_reward, server-side.
     */
    suspend fun saveOfferActivity(
        zyneUserId: String, offerId: String, offerName: String, trackingId: String,
        affiliateUrl: String, reward: Double
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val uuid = resolveUuid(zyneUserId) ?: getCurrentAuthUserId()
                ?: return@withContext Result.failure(Exception("User not resolved"))
            client.postgrest.from("offer_activities").insert(buildJsonObject {
                put("id", trackingId); put("profile_id", uuid); put("offer_id", offerId)
                put("offer_name", offerName); put("tracking_id", trackingId)
                put("affiliate_url", affiliateUrl); put("reward", reward); put("status", "Started")
            })
            Result.success(Unit)
        } catch (e: Exception) { Log.w(TAG, "saveOfferActivity: ${e.message}"); Result.failure(e) }
    }

    // ======================================================================
    // AUDIT LOGS — admin only, per RLS; writes happen inside the RPC
    // functions themselves for money-moving actions (see 003_functions.sql).
    // This is only needed for the two admin actions with no dedicated RPC
    // (save/delete offer, save/delete banner, etc. — non-money admin CRUD).
    // ======================================================================
    suspend fun saveAuditLog(adminEmail: String, action: String, details: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                client.postgrest.from("audit_logs").insert(buildJsonObject {
                    put("admin_email", adminEmail); put("action", action); put("details", details)
                })
                Result.success(Unit)
            } catch (e: Exception) { Result.failure(e) }
        }

    suspend fun fetchAuditLogs(): List<AuditLogEntity> = withContext(Dispatchers.IO) {
        try { client.postgrest.from("audit_logs").select().decodeList() } catch (e: Exception) { emptyList() }
    }

    // ======================================================================
    // REALTIME — verified against the current supabase-kt 3.5.0 API
    // (io.github.jan.supabase.realtime.postgresChangeFlow + channel.subscribe()),
    // confirmed against the official Supabase Kotlin quickstart and multiple
    // working reference implementations, not guessed.
    // ======================================================================

    /** Live-updates the caller's own profile row (wallet balance etc.). */
    suspend fun observeOwnProfile(zyneUserId: String): Flow<UserEntity?> {
        val uuid = resolveUuid(zyneUserId) ?: zyneUserId
        val ch = client.realtime.channel("profile-$uuid")
        val flow = ch.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "profiles"
            filter("id", FilterOperator.EQ, uuid)
        }
        ch.subscribe()
        return flow.map { fetchProfileByAuthId(uuid) }
    }

    /** Live-updates the caller's own withdrawals (status Pending -> Approved -> Paid/Rejected). */
    suspend fun observeOwnWithdrawals(zyneUserId: String): Flow<List<WithdrawalEntity>> {
        val uuid = resolveUuid(zyneUserId) ?: zyneUserId
        val ch = client.realtime.channel("withdrawals-$uuid")
        val flow = ch.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "withdrawals"
            filter("profile_id", FilterOperator.EQ, uuid)
        }
        ch.subscribe()
        return flow.map { fetchWithdrawalsForUser(zyneUserId) }
    }

    /** Live-updates the caller's own notifications. */
    suspend fun observeOwnNotifications(zyneUserId: String): Flow<List<NotificationEntity>> {
        val uuid = resolveUuid(zyneUserId) ?: zyneUserId
        val ch = client.realtime.channel("notifications-$uuid")
        val flow = ch.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "notifications"
            filter("profile_id", FilterOperator.EQ, uuid)
        }
        ch.subscribe()
        return flow.map { fetchNotifications(zyneUserId) }
    }
}
