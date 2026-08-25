package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.data.local.AnnouncementEntity
import com.example.data.local.AppDatabase
import com.example.data.local.AuditLogEntity
import com.example.data.local.BannerEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.OfferActivityEntity
import com.example.data.local.OfferEntity
import com.example.data.local.ReferralEntity
import com.example.data.local.SettingsEntity
import com.example.data.local.TransactionEntity
import com.example.data.local.UserEntity
import com.example.data.local.WithdrawalEntity
import com.example.data.supabase.SupabaseManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.random.Random

/**
 * ==========================================================================
 * ZYNE OFFERS — REPOSITORY (Supabase-backed)
 *
 * Every public function signature here is UNCHANGED from the Firebase
 * version — MainViewModel and every screen call these exactly as before.
 * Only the internals moved: FirebaseManager -> SupabaseManager, Firestore ->
 * Postgres RPCs/tables. Room remains the local cache layer feeding every UI
 * Flow, same as before, now fed by Supabase instead of Firebase.
 * ==========================================================================
 */
class ZyneRepository(context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val userDao = db.userDao()
    private val offerDao = db.offerDao()
    private val offerActivityDao = db.offerActivityDao()
    private val transactionDao = db.transactionDao()
    private val withdrawalDao = db.withdrawalDao()
    private val notificationDao = db.notificationDao()
    private val bannerDao = db.bannerDao()
    private val announcementDao = db.announcementDao()
    private val settingsDao = db.settingsDao()
    private val referralDao = db.referralDao()
    private val auditLogDao = db.auditLogDao()

    // TODO before shipping: move these two values out of source into
    // BuildConfig fields (populated from a non-committed local.properties /
    // CI secret) — they are the PUBLIC anon key only (never service_role),
    // so it's not a security defect to ship them in the APK the way a
    // service_role key would be, but they still shouldn't be hardcoded
    // literals in version control long-term.
    val supabaseManager = SupabaseManager(
        supabaseUrl = "https://reazpwuzdlzgmxlotzkm.supabase.co",
        supabaseAnonKey = "sb_publishable_Erlm2kIPMaQKdMmxzPvekQ_NxqM5120"
    )

    private val prefs = context.getSharedPreferences("zyne_prefs", Context.MODE_PRIVATE)
    private val _currentUserId = MutableStateFlow<String?>(prefs.getString("logged_in_user_id", null))
    val currentUserId: StateFlow<String?> = _currentUserId.asStateFlow()

    private val coroutineScope = CoroutineScope(Dispatchers.IO)

    init {
        coroutineScope.launch {
            seedInitialDataIfNeeded()

            val savedUserId = prefs.getString("logged_in_user_id", null)
            val hasSupabaseSession = supabaseManager.restoreSession()

            if (savedUserId != null && hasSupabaseSession) {
                _currentUserId.value = savedUserId
                attachUserListeners(savedUserId)
                try { com.onesignal.OneSignal.login(savedUserId) } catch (e: Exception) { Log.w("ZyneRepository", "OneSignal re-login: ${e.message}") }
            } else if (hasSupabaseSession) {
                // Session survived (e.g. app restart) but our own pref cache
                // didn't — resolve via the CURRENT Supabase Auth session
                // directly, which is the single most reliable lookup (no
                // uid_map bridge needed at all: auth.uid() IS profiles.id).
                val profile = supabaseManager.fetchOwnProfile()
                if (profile != null) {
                    userDao.insertOrUpdateUser(profile)
                    _currentUserId.value = profile.userId
                    prefs.edit().putString("logged_in_user_id", profile.userId).apply()
                    attachUserListeners(profile.userId)
                    try { com.onesignal.OneSignal.login(profile.userId) } catch (e: Exception) { Log.w("ZyneRepository", "OneSignal re-login: ${e.message}") }
                }
            }

            refreshGlobalCollections()
        }
    }

    private suspend fun refreshGlobalCollections() {
        try {
            offerDao.deleteAllOffers()
            offerDao.insertOrUpdateOffers(supabaseManager.fetchAllOffers())

            bannerDao.deleteAllBanners()
            supabaseManager.fetchActiveBanners().forEach { bannerDao.insertOrUpdateBanner(it) }

            supabaseManager.fetchActiveAnnouncement()?.let {
                announcementDao.deleteAllAnnouncements()
                announcementDao.insertOrUpdateAnnouncement(it)
            }

            settingsDao.updateSettings(supabaseManager.fetchSettings())
        } catch (e: Exception) {
            Log.w("ZyneRepository", "refreshGlobalCollections: ${e.message}")
        }
    }

    /**
     * Realtime mirrors for the signed-in user's own row/lists (wallet
     * balance, withdrawal status, notifications) — Postgres `postgres_changes`
     * subscriptions feeding straight into Room, replacing the old Firestore
     * onSnapshot listeners. See SupabaseManager's REALTIME section for the
     * verified supabase-kt 3.5.0 API this relies on.
     */
    private fun attachUserListeners(userId: String) {
        coroutineScope.launch {
            try {
                supabaseManager.observeOwnProfile(userId).collectLatest { updated ->
                    if (updated != null) userDao.insertOrUpdateUser(updated)
                }
            } catch (e: Exception) { Log.w("ZyneRepository", "profile realtime: ${e.message}") }
        }
        coroutineScope.launch {
            try {
                supabaseManager.observeOwnWithdrawals(userId).collectLatest { list ->
                    list.forEach { withdrawalDao.insertOrUpdateWithdrawal(it) }
                }
            } catch (e: Exception) { Log.w("ZyneRepository", "withdrawals realtime: ${e.message}") }
        }
        coroutineScope.launch {
            try {
                supabaseManager.observeOwnNotifications(userId).collectLatest { list ->
                    list.forEach { notificationDao.insertNotification(it) }
                }
            } catch (e: Exception) { Log.w("ZyneRepository", "notifications realtime: ${e.message}") }
        }
        // Transactions and referrals: no dedicated realtime subscription
        // (low update frequency, not the kind of "must feel live" data the
        // PRD calls out) — refreshed on-demand via refreshUserFinancials()
        // below instead of an open Realtime channel, per the instruction to
        // "use reliable refresh/query logic rather than broken speculative
        // APIs" where Realtime isn't actually required.
        coroutineScope.launch { refreshUserFinancials(userId) }
    }

    suspend fun refreshUserFinancials(userId: String) = withContext(Dispatchers.IO) {
        try {
            supabaseManager.fetchTransactionsForUser(userId).forEach { transactionDao.insertTransaction(it) }
            supabaseManager.fetchReferralsForReferrer(userId).let { referralDao.insertOrUpdateReferrals(it) }
        } catch (e: Exception) {
            Log.w("ZyneRepository", "refreshUserFinancials: ${e.message}")
        }
    }

    private suspend fun seedInitialDataIfNeeded() {
        if (settingsDao.getSettingsDirect() == null) {
            settingsDao.updateSettings(SettingsEntity(id = 1))
        }
    }

    // ======================================================================
    // AUTHENTICATION & DEVICE BINDING
    // ======================================================================
    suspend fun loginWithGoogle(
        email: String,
        displayName: String,
        photoUrl: String,
        deviceId: String,
        inputReferralCode: String?
    ): Result<UserEntity> {
        return withContext(Dispatchers.IO) {
            val normalizedEmail = email.trim().lowercase()
            val isAuthorizedAdmin = normalizedEmail == "buddepubasu123@gmail.com"

            if (!supabaseManager.hasActiveSession()) {
                return@withContext Result.failure(Exception("No active Supabase Auth session — Google sign-in did not complete."))
            }

            // PRIMARY identity resolution: auth.uid() IS profiles.id in
            // Postgres, so this is a single direct-PK lookup — no uid_map
            // bridge collection needed at all (that was a Firestore-only
            // workaround; see supabase/migrations/001_schema.sql).
            val existingUser = supabaseManager.fetchOwnProfile()

            // Server-verifiable device binding — enforced by device_bindings
            // being a real Postgres table with device_id as its PRIMARY KEY
            // (see fn_claim_device_binding), not local app storage.
            val claim = supabaseManager.claimDeviceBinding(deviceId)
            if (claim.isFailure) {
                return@withContext Result.failure(
                    claim.exceptionOrNull() ?: Exception("This device is already registered to another account.")
                )
            }

            val userToReturn: UserEntity = if (existingUser != null) {
                if (existingUser.isBanned) {
                    return@withContext Result.failure(Exception("Your account has been suspended. Please contact support."))
                }
                supabaseManager.updateProfileBasicFields(
                    displayName = displayName.ifBlank { existingUser.displayName },
                    photoUrl = photoUrl.ifBlank { existingUser.photoUrl },
                    deviceId = deviceId
                )
                val updatedUser = existingUser.copy(
                    deviceId = deviceId,
                    displayName = displayName.ifBlank { existingUser.displayName },
                    photoUrl = photoUrl.ifBlank { existingUser.photoUrl },
                    isAdmin = isAuthorizedAdmin
                )
                userDao.insertOrUpdateUser(updatedUser)
                updatedUser
            } else {
                val newUserId = generateUniqueUserId()

                var referredBy = ""
                if (!inputReferralCode.isNullOrBlank()) {
                    val code = inputReferralCode.trim().uppercase()
                    val referrer = supabaseManager.fetchProfileByZyneId(code)
                    if (referrer != null && referrer.userId != newUserId) {
                        referredBy = referrer.userId
                    }
                }

                val createResult = supabaseManager.createProfile(
                    zyneUserId = newUserId,
                    email = normalizedEmail,
                    displayName = displayName.ifBlank { "Zyne User" },
                    photoUrl = photoUrl,
                    deviceId = deviceId,
                    referredByCode = referredBy
                )
                val newUser = createResult.getOrElse {
                    return@withContext Result.failure(it)
                }
                userDao.insertOrUpdateUser(newUser)

                // Idempotent DB-level referral creation already happened
                // inside createProfile() (fn_create_referral RPC) — mirror
                // it locally for the UI's Referral screen. This is a real
                // read-back, not a re-creation: referrals.friend_id being a
                // PRIMARY KEY means the server is the only source of truth
                // for whether this actually got created.
                if (referredBy.isNotEmpty()) {
                    supabaseManager.fetchReferralsForReferrer(referredBy)
                        .find { it.friendUserId == newUserId }
                        ?.let { referralDao.insertOrUpdateReferral(it) }
                }

                supabaseManager.saveOwnNotification(
                    zyneUserId = newUserId,
                    title = "Welcome to Zyne Offers!",
                    message = "Your User ID is $newUserId. Complete brand offers to earn real cash rewards withdrawable via UPI!",
                    type = "WELCOME"
                )
                notificationDao.insertNotification(
                    NotificationEntity(
                        id = UUID.randomUUID().toString(), userId = newUserId,
                        title = "Welcome to Zyne Offers!",
                        message = "Your User ID is $newUserId. Complete brand offers to earn real cash rewards withdrawable via UPI!",
                        type = "WELCOME"
                    )
                )

                newUser
            }

            _currentUserId.value = userToReturn.userId
            prefs.edit().putString("logged_in_user_id", userToReturn.userId).apply()
            attachUserListeners(userToReturn.userId)

            // OneSignal identity association: Supabase Auth UID -> Zyne User
            // ID -> OneSignal external_id, exactly the chain required — the
            // permanent Zyne ID, never a random/generated one.
            try {
                com.onesignal.OneSignal.login(userToReturn.userId)
            } catch (e: Exception) {
                Log.w("ZyneRepository", "OneSignal.login failed: ${e.message}")
            }

            Result.success(userToReturn)
        }
    }

    private suspend fun generateUniqueUserId(): String {
        var id: String
        do {
            val randomDigits = Random.nextInt(100000, 999999)
            id = "ZY$randomDigits"
        } while (userDao.getUserByIdDirect(id) != null || supabaseManager.fetchProfileByZyneId(id) != null)
        return id
    }

    fun logout() {
        coroutineScope.launch { supabaseManager.signOut() }
        // Correctly detach push identity so the NEXT person to use this
        // device doesn't inherit the previous account's notifications.
        try {
            com.onesignal.OneSignal.logout()
        } catch (e: Exception) {
            Log.w("ZyneRepository", "OneSignal.logout failed: ${e.message}")
        }
        prefs.edit().remove("logged_in_user_id").apply()
        _currentUserId.value = null
    }

    // ======================================================================
    // READ FLOWS — unchanged: still Room-backed, now fed by Supabase.
    // ======================================================================
    fun getCurrentUserFlow(userId: String): Flow<UserEntity?> = userDao.getUserById(userId)

    val activeOffersFlow: Flow<List<OfferEntity>> = offerDao.getActiveOffers()
    val allOffersFlow: Flow<List<OfferEntity>> = offerDao.getAllOffers()
    fun getOfferFlow(offerId: String): Flow<OfferEntity?> = offerDao.getOfferById(offerId)

    val activeBannersFlow: Flow<List<BannerEntity>> = bannerDao.getActiveBanners()
    val allBannersFlow: Flow<List<BannerEntity>> = bannerDao.getAllBanners()

    val activeAnnouncementFlow: Flow<AnnouncementEntity?> = announcementDao.getActiveAnnouncement()
    val allAnnouncementsFlow: Flow<List<AnnouncementEntity>> = announcementDao.getAllAnnouncements()

    val settingsFlow: Flow<SettingsEntity?> = settingsDao.getSettings()

    fun getUserTransactionsFlow(userId: String): Flow<List<TransactionEntity>> = transactionDao.getTransactionsByUserId(userId)
    fun getUserWithdrawalsFlow(userId: String): Flow<List<WithdrawalEntity>> = withdrawalDao.getWithdrawalsByUserId(userId)
    fun getUserNotificationsFlow(userId: String): Flow<List<NotificationEntity>> = notificationDao.getNotificationsByUserId(userId)
    fun getUnreadCountFlow(userId: String): Flow<Int> = notificationDao.getUnreadCount(userId)
    fun getUserReferralsFlow(userId: String): Flow<List<ReferralEntity>> = referralDao.getReferralsByReferrer(userId)

    /** Admin-only: every referral relationship across the whole platform (PRD 13.7). */
    fun getAllReferralsFlow(): Flow<List<ReferralEntity>> = referralDao.getAllReferrals()

    val allUsersFlow: Flow<List<UserEntity>> = userDao.getAllUsers()
    val allWithdrawalsFlow: Flow<List<WithdrawalEntity>> = withdrawalDao.getAllWithdrawals()
    val allTransactionsFlow: Flow<List<TransactionEntity>> = transactionDao.getAllTransactions()
    val auditLogsFlow: Flow<List<AuditLogEntity>> = auditLogDao.getAllAuditLogs()

    /** Admin screens: pull-refresh from Supabase into Room (used since these lists have no open Realtime channel). */
    suspend fun refreshAdminData() = withContext(Dispatchers.IO) {
        try {
            supabaseManager.fetchAllProfiles().forEach { userDao.insertOrUpdateUser(it) }
            supabaseManager.fetchAllWithdrawals().forEach { withdrawalDao.insertOrUpdateWithdrawal(it) }
            supabaseManager.fetchAllReferrals().let { referralDao.insertOrUpdateReferrals(it) }
            supabaseManager.fetchAllBanners().forEach { bannerDao.insertOrUpdateBanner(it) }
            supabaseManager.fetchAllOffers().let { offerDao.insertOrUpdateOffers(it) }
            supabaseManager.fetchAuditLogs().forEach { auditLogDao.insertAuditLog(it) }
        } catch (e: Exception) {
            Log.w("ZyneRepository", "refreshAdminData: ${e.message}")
        }
    }

    suspend fun adminSearchUsers(query: String): List<UserEntity> = withContext(Dispatchers.IO) {
        val results = supabaseManager.adminSearchUsers(query)
        results.forEach { userDao.insertOrUpdateUser(it) }
        results
    }

    // ======================================================================
    // USER ACTIONS
    // ======================================================================
    suspend fun markAllNotificationsRead(userId: String) {
        withContext(Dispatchers.IO) { notificationDao.markAllAsRead(userId) }
    }

    suspend fun requestWithdrawal(userId: String, amount: Double, upiId: String): Result<WithdrawalEntity> {
        return withContext(Dispatchers.IO) {
            // Fast, user-friendly pre-checks only — NOT authoritative. The
            // real balance/pending-lock check happens inside
            // fn_request_withdrawal against the LIVE row, never Room.
            val user = userDao.getUserByIdDirect(userId)
                ?: return@withContext Result.failure(Exception("User not found"))

            val cleanedUpi = upiId.trim()
            if (!cleanedUpi.contains("@") || cleanedUpi.length < 5) {
                return@withContext Result.failure(Exception("Invalid UPI ID format. Example: user@upi or mobile@paytm"))
            }

            val result = supabaseManager.requestWithdrawal(amount, cleanedUpi)

            result.fold(
                onSuccess = { withdrawalId ->
                    val withdrawal = WithdrawalEntity(
                        id = withdrawalId, userId = userId, userName = user.displayName,
                        amount = amount, upiId = cleanedUpi, status = "Pending",
                        requestedAt = System.currentTimeMillis()
                    )
                    withdrawalDao.insertOrUpdateWithdrawal(withdrawal)
                    userDao.insertOrUpdateUser(
                        user.copy(availableBalance = user.availableBalance - amount, hasPendingWithdrawal = true)
                    )
                    Result.success(withdrawal)
                },
                onFailure = { Result.failure(it) }
            )
        }
    }

    // ======================================================================
    // OPERATOR / ADMIN ACTIONS
    // ======================================================================
    suspend fun recordOfferClick(
        userId: String,
        offerId: String,
        offerName: String,
        affiliateUrl: String,
        reward: Double
    ): OfferActivityEntity {
        return withContext(Dispatchers.IO) {
            val trackingId = "TRK_${System.currentTimeMillis()}_${Random.nextInt(1000, 9999)}"
            val activity = OfferActivityEntity(
                id = trackingId, userId = userId, offerId = offerId, offerName = offerName,
                trackingId = trackingId, affiliateUrl = affiliateUrl, reward = reward,
                status = "Started", startedAt = System.currentTimeMillis()
            )
            offerActivityDao.insertOrUpdateActivity(activity)
            supabaseManager.saveOfferActivity(userId, offerId, offerName, trackingId, affiliateUrl, reward)
            activity
        }
    }

    suspend fun adminCreditReward(
        userId: String,
        amount: Double,
        offerName: String,
        adminEmail: String,
        note: String,
        completionReference: String = "",
        offerId: String = ""
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            val safeOfferId = if (offerId.isNotBlank()) offerId else offerName
            val safeCompRef = if (completionReference.isNotBlank()) completionReference else "COMP_${System.currentTimeMillis()}_${Random.nextInt(1000, 9999)}"

            // The ONE real atomic operation: reward credit + referral
            // qualification cascade, entirely server-side inside
            // fn_admin_credit_reward (see 003_functions.sql). No client
            // arithmetic anywhere in this path.
            val result = supabaseManager.adminCreditReward(
                zyneUserId = userId, amount = amount, offerId = safeOfferId, offerName = offerName,
                adminEmail = adminEmail, note = note, completionReference = safeCompRef
            )
            if (result.isFailure) {
                return@withContext Result.failure(result.exceptionOrNull() ?: Exception("Failed to credit reward"))
            }

            // Mirror the now-authoritative state into Room by re-fetching —
            // not by reconstructing the transaction/notification rows
            // client-side, since those were already correctly written
            // server-side inside the same RPC transaction.
            val freshUser = supabaseManager.fetchProfileByZyneId(userId)
            if (freshUser != null) userDao.insertOrUpdateUser(freshUser)
            refreshUserFinancials(userId)

            // If this credit qualified a referral, the referrer's balance
            // also changed server-side — refresh their cached row too, best
            // effort (their own device's Realtime subscription is the
            // authoritative sync path if they're online; this just avoids a
            // stale admin-side view of that referrer in the interim).
            val referrerZyneId = referralDao.getReferralForFriend(userId)?.referrerUserId
            if (referrerZyneId != null) {
                supabaseManager.fetchProfileByZyneId(referrerZyneId)?.let { userDao.insertOrUpdateUser(it) }
            }

            Result.success("Reward of ₹${amount.toInt()} credited successfully to $userId")
        }
    }

    suspend fun adminRejectReward(userId: String, offerName: String, reason: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            // No balance ever moved for a rejected reward, so there is
            // nothing to reverse — this is a record-only action, logged via
            // a plain audit_logs insert (admin-only per RLS).
            supabaseManager.saveOwnNotification(
                zyneUserId = userId, title = "Reward Verification Failed",
                message = "Your submission for '$offerName' was rejected. Reason: $reason", type = "REWARD"
            )
            notificationDao.insertNotification(
                NotificationEntity(
                    id = UUID.randomUUID().toString(), userId = userId,
                    title = "Reward Verification Failed",
                    message = "Your submission for '$offerName' was rejected. Reason: $reason", type = "REWARD"
                )
            )
            supabaseManager.saveAuditLog(adminEmail, "REJECT_REWARD", "Rejected reward for user $userId ($offerName). Reason: $reason")
        }
    }

    suspend fun adminApproveWithdrawal(withdrawalId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            val result = supabaseManager.adminApproveWithdrawal(withdrawalId)
            if (result.isFailure) {
                Log.e("ZyneRepository", "adminApproveWithdrawal failed: ${result.exceptionOrNull()?.message}")
                return@withContext
            }
            withdrawalDao.getAllWithdrawals()
            refreshAdminData()
        }
    }

    suspend fun adminMarkWithdrawalPaid(withdrawalId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            val result = supabaseManager.adminMarkWithdrawalPaid(withdrawalId)
            if (result.isFailure) {
                Log.e("ZyneRepository", "adminMarkWithdrawalPaid failed: ${result.exceptionOrNull()?.message}")
                return@withContext
            }
            refreshAdminData()
        }
    }

    suspend fun adminRejectWithdrawal(withdrawalId: String, reason: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            val result = supabaseManager.adminRejectWithdrawal(withdrawalId, reason)
            if (result.isFailure) {
                Log.e("ZyneRepository", "adminRejectWithdrawal failed: ${result.exceptionOrNull()?.message}")
                return@withContext
            }
            refreshAdminData()
        }
    }

    suspend fun adminSaveOffer(offer: OfferEntity, adminEmail: String) {
        withContext(Dispatchers.IO) {
            offerDao.insertOrUpdateOffer(offer)
            supabaseManager.saveOffer(offer)
            supabaseManager.saveAuditLog(adminEmail, "SAVE_OFFER", "Saved offer '${offer.name}' (ID: ${offer.id}, Reward: ₹${offer.rewardAmount})")
        }
    }

    suspend fun adminDeleteOffer(offerId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            offerDao.deleteOffer(offerId)
            supabaseManager.deleteOffer(offerId)
            supabaseManager.saveAuditLog(adminEmail, "DELETE_OFFER", "Deleted offer $offerId")
        }
    }

    suspend fun adminSaveBanner(banner: BannerEntity, adminEmail: String) {
        withContext(Dispatchers.IO) {
            bannerDao.insertOrUpdateBanner(banner)
            supabaseManager.saveBanner(banner)
            supabaseManager.saveAuditLog(adminEmail, "SAVE_BANNER", "Saved banner '${banner.title}'")
        }
    }

    suspend fun adminDeleteBanner(bannerId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            bannerDao.deleteBanner(bannerId)
            supabaseManager.deleteBanner(bannerId)
            supabaseManager.saveAuditLog(adminEmail, "DELETE_BANNER", "Deleted banner $bannerId")
        }
    }

    suspend fun adminSaveAnnouncement(announcement: AnnouncementEntity, adminEmail: String) {
        withContext(Dispatchers.IO) {
            announcementDao.insertOrUpdateAnnouncement(announcement)
            supabaseManager.saveAnnouncement(announcement)
            supabaseManager.saveAuditLog(adminEmail, "SAVE_ANNOUNCEMENT", "Updated announcement content.")
        }
    }

    suspend fun adminUpdateSettings(settings: SettingsEntity, adminEmail: String) {
        withContext(Dispatchers.IO) {
            settingsDao.updateSettings(settings.copy(id = 1))
            supabaseManager.updateSettings(settings.copy(id = 1))
            supabaseManager.saveAuditLog(
                adminEmail, "UPDATE_SETTINGS",
                "Updated app settings (Maintenance: ${settings.isMaintenanceMode}, MinWD: ₹${settings.minWithdrawalAmount}, TrackingURL: ${settings.trackingUrl})"
            )
        }
    }

    suspend fun adminToggleUserBan(userId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            val user = userDao.getUserByIdDirect(userId) ?: return@withContext
            val newBanState = !user.isBanned
            userDao.updateUser(user.copy(isBanned = newBanState))
            supabaseManager.setUserBanned(userId, newBanState)
            supabaseManager.saveAuditLog(adminEmail, "TOGGLE_USER_BAN", "User $userId ban status changed to $newBanState")
        }
    }

    suspend fun adminResetDeviceBinding(userId: String, adminEmail: String) {
        withContext(Dispatchers.IO) {
            val result = supabaseManager.adminResetDeviceBinding(userId)
            if (result.isFailure) {
                Log.e("ZyneRepository", "adminResetDeviceBinding failed: ${result.exceptionOrNull()?.message}")
                return@withContext
            }
            val newDeviceId = "RESET_${System.currentTimeMillis()}"
            userDao.resetDeviceId(userId, newDeviceId)
            supabaseManager.saveAuditLog(adminEmail, "RESET_DEVICE_BINDING", "Reset device binding for user $userId")
        }
    }
}
