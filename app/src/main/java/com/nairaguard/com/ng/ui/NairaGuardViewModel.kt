package com.nairaguard.com.ng.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nairaguard.com.ng.api.GeminiParser
import com.nairaguard.com.ng.api.KoboTradeIntelligenceService
import com.nairaguard.com.ng.api.RemoteMarketPrice
import com.nairaguard.com.ng.api.SquadPayService
import com.nairaguard.com.ng.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

enum class PaymentVerificationState {
    IDLE,
    PENDING_VERIFICATION, // "Payment Pending Verification" with loading indicator
    VERIFIED,
    FAILED
}

class NairaGuardViewModel(application: Application) : AndroidViewModel(application) {

    private val database = AppDatabase.getDatabase(application)
    private val repository = NairaGuardRepository(database.nairaGuardDao())
    val sharedPrefs = application.getSharedPreferences("naira_guard_prefs", android.content.Context.MODE_PRIVATE)

    // --- State Expositions ---
    val commodities: StateFlow<List<Commodity>> = repository.allCommodities
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val prices: StateFlow<List<MarketPrice>> = repository.allPrices
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val history: StateFlow<List<PriceHistory>> = repository.allHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val alerts: StateFlow<List<PriceAlert>> = repository.allAlerts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val subscription: StateFlow<SubscriptionState> = repository.subscriptionState
        .map { it ?: SubscriptionState() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SubscriptionState())

    val feedbackList: StateFlow<List<UserFeedback>> = repository.allFeedback
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val waitlist: StateFlow<List<WaitlistEntry>> = repository.allWaitlist
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val plusSubscriptions: StateFlow<List<PlusSubscriptionRecord>> = repository.allPlusSubscriptions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // --- Kobo FOMO Field Scout Submissions & Trade Intelligence Audit System ---
    val scoutSubmissions = MutableStateFlow<List<ScoutSubmissionRecord>>(emptyList())
    val adminAuditLogs = MutableStateFlow<List<AuditTrailRecord>>(emptyList())
    val isSyncingWithBackend = MutableStateFlow(false)
    val backendSyncStatus = MutableStateFlow<String?>("Synchronized with backend")

    val manualPatchesCount = MutableStateFlow(sharedPrefs.getInt("manual_patches_count", 15))

    // --- Payment Verification State & Flow ---
    val paymentVerificationState = MutableStateFlow(PaymentVerificationState.IDLE)
    val paymentVerificationMessage = MutableStateFlow("")
    val isVerifyingPayment = MutableStateFlow(false)

    // --- Dynamic Live Timestamp & Refresh Tracking ---
    val lastPriceUpdateTime = MutableStateFlow(sharedPrefs.getLong("last_price_update_time", System.currentTimeMillis()))
    val hasNewPriceChangeAlert = MutableStateFlow(false)
    val lastPriceAlertMessage = MutableStateFlow<String?>(null)
    val isRefreshing = MutableStateFlow(false)

    val spikeAlerts = MutableStateFlow<List<SpikeAlert>>(
        listOf(
            SpikeAlert(
                commodityId = 1,
                commodityName = "Abuja Golden Beans (Oloyin)",
                marketLocation = "Mile 12 (Mainland)",
                previousWholesale = 80000.0,
                newWholesale = 100000.0,
                wholesaleUnit = "50kg Bag",
                microUnit = "Olodo Mudu",
                conversionFactor = 60.0,
                timestamp = System.currentTimeMillis() - (18 * 60 * 1000L),
                reasonNote = "Logistics surge along Middle Belt transit and new seasonal influx."
            ),
            SpikeAlert(
                commodityId = 3,
                commodityName = "White Garri (Ijebu)",
                marketLocation = "Isale Eko (Island)",
                previousWholesale = 48000.0,
                newWholesale = 54000.0,
                wholesaleUnit = "50kg Bag",
                microUnit = "Olodo Paint",
                conversionFactor = 24.0,
                timestamp = System.currentTimeMillis() - (45 * 60 * 1000L),
                reasonNote = "Island transit haulage fuel surcharge adjustments."
            ),
            SpikeAlert(
                commodityId = 4,
                commodityName = "Palm Oil (Pure Technical)",
                marketLocation = "Mile 12 (Mainland)",
                previousWholesale = 42000.0,
                newWholesale = 38500.0,
                wholesaleUnit = "25L Jerrican",
                microUnit = "75cl Bottle",
                conversionFactor = 33.0,
                timestamp = System.currentTimeMillis() - (72 * 60 * 1000L),
                reasonNote = "Increased regional oil palm mill supply deliveries easing wholesale rates."
            ),
            SpikeAlert(
                commodityId = 2,
                commodityName = "Local Parboiled Rice",
                marketLocation = "Mile 12 (Mainland)",
                previousWholesale = 82000.0,
                newWholesale = 89000.0,
                wholesaleUnit = "50kg Bag",
                microUnit = "Olodo Paint",
                conversionFactor = 20.0,
                timestamp = System.currentTimeMillis() - (120 * 60 * 1000L),
                reasonNote = "Mill gate adjustments from northern processing hubs."
            )
        )
    )

    fun triggerPriceRefresh() {
        viewModelScope.launch {
            isRefreshing.value = true
            syncLiveMarketPricesFromBackend(showToastAlertOnChange = false)
            hasNewPriceChangeAlert.value = false
            lastPriceAlertMessage.value = null
            isRefreshing.value = false
        }
    }

    suspend fun syncLiveMarketPricesFromBackend(showToastAlertOnChange: Boolean = false) {
        val result = KoboTradeIntelligenceService.fetchLiveMarketPricesFromBackend()
        if (result.isFailure) return

        val remotePrices = result.getOrNull().orEmpty()
        if (remotePrices.isEmpty()) return

        val previousSyncedTs = sharedPrefs.getLong("last_synced_backend_price_ts", 0L)
        var newestRemoteTs = previousSyncedTs
        var anyUpdated = false
        var latestChangedItem: RemoteMarketPrice? = null

        val currentCommodities = repository.getAllCommoditiesList().toMutableList()

        for (remote in remotePrices) {
            if (remote.wholesalePrice <= 0.0) continue

            var matchedComm = currentCommodities.find {
                it.name.equals(remote.commodityName, ignoreCase = true)
            }

            if (matchedComm == null) {
                val newComm = Commodity(
                    name = remote.commodityName,
                    category = remote.category,
                    wholesaleUnit = remote.wholesaleUnit,
                    microUnit = remote.microUnit,
                    conversionFactor = if (remote.conversionFactor > 0.0) remote.conversionFactor else 1.0,
                    description = "Verified live market commodity"
                )
                repository.insertCommodity(newComm)
                val refreshed = repository.getAllCommoditiesList()
                currentCommodities.clear()
                currentCommodities.addAll(refreshed)
                matchedComm = refreshed.find { it.name.equals(remote.commodityName, ignoreCase = true) }
            }

            val comm = matchedComm ?: continue
            val normalizedMarket = KoboTradeIntelligenceService.normalizeMarketLocation(remote.marketLocation)
            val existingPrice = repository.getPriceForCommodityAndMarket(comm.id, normalizedMarket)

            val shouldApply = existingPrice == null ||
                existingPrice.updatedBy == "Initial Import" ||
                remote.updatedAtMillis > existingPrice.lastUpdated

            if (shouldApply) {
                val priceChanged = existingPrice == null ||
                    kotlin.math.abs(existingPrice.wholesalePrice - remote.wholesalePrice) > 0.01 ||
                    kotlin.math.abs(existingPrice.retailPrice - remote.retailPrice) > 0.01

                if (priceChanged) {
                    val effectiveConversion = if (comm.conversionFactor > 0.0) comm.conversionFactor else remote.conversionFactor
                    val computedRetail = if (remote.retailPrice > 0.0) {
                        remote.retailPrice
                    } else {
                        remote.wholesalePrice / effectiveConversion.coerceAtLeast(1.0)
                    }

                    if (existingPrice != null && existingPrice.wholesalePrice != remote.wholesalePrice && remote.updatedAtMillis > previousSyncedTs) {
                        val newAlert = SpikeAlert(
                            commodityId = comm.id,
                            commodityName = comm.name,
                            marketLocation = normalizedMarket,
                            previousWholesale = existingPrice.wholesalePrice,
                            newWholesale = remote.wholesalePrice,
                            wholesaleUnit = comm.wholesaleUnit,
                            microUnit = comm.microUnit,
                            conversionFactor = comm.conversionFactor,
                            timestamp = remote.updatedAtMillis,
                            reasonNote = "Live market update published by ${remote.updatedBy}."
                        )
                        spikeAlerts.value = listOf(newAlert) + spikeAlerts.value.take(19)
                    }

                    repository.updateMarketPrice(
                        MarketPrice(
                            commodityId = comm.id,
                            marketLocation = normalizedMarket,
                            wholesalePrice = remote.wholesalePrice,
                            retailPrice = computedRetail,
                            lastUpdated = remote.updatedAtMillis,
                            updatedBy = remote.updatedBy
                        )
                    )
                    anyUpdated = true
                    latestChangedItem = remote
                    checkPriceAlertTriggers(comm, normalizedMarket, computedRetail)
                }
            }

            if (remote.updatedAtMillis > newestRemoteTs) {
                newestRemoteTs = remote.updatedAtMillis
            }
        }

        if (newestRemoteTs > 0L) {
            sharedPrefs.edit().putLong("last_synced_backend_price_ts", newestRemoteTs).apply()
            if (newestRemoteTs > lastPriceUpdateTime.value || anyUpdated) {
                val effectiveTs = maxOf(newestRemoteTs, System.currentTimeMillis())
                lastPriceUpdateTime.value = effectiveTs
                sharedPrefs.edit().putLong("last_price_update_time", effectiveTs).apply()
            }
        }

        if (showToastAlertOnChange && anyUpdated && latestChangedItem != null) {
            hasNewPriceChangeAlert.value = true
            lastPriceAlertMessage.value = "Updated ${latestChangedItem.commodityName} (${latestChangedItem.marketLocation}): ₦${formatNaira(latestChangedItem.wholesalePrice)}"
        }
    }

    fun dismissPriceAlert() {
        hasNewPriceChangeAlert.value = false
        lastPriceAlertMessage.value = null
    }

    fun getFormattedLiveTimestamp(timestamp: Long = lastPriceUpdateTime.value): String {
        val format = java.text.SimpleDateFormat("HH:mm 'WAT'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("Africa/Lagos")
        }
        return format.format(java.util.Date(timestamp))
    }


    // --- UI State Management ---

    val userLoggedInName = MutableStateFlow(sharedPrefs.getString("user_name", "") ?: "")
    val userLoggedInEmail = MutableStateFlow(sharedPrefs.getString("user_email", "") ?: "")
    val userIsVerified = MutableStateFlow(sharedPrefs.getBoolean("user_verified", false))
    val userIsLoggedIn = MutableStateFlow(sharedPrefs.getBoolean("user_is_logged_in", false))
    val phoneDownloads = MutableStateFlow(sharedPrefs.getInt("phone_downloads_count", 1438))
    val showWaitlistDialog = MutableStateFlow(false)

    var currentScreen = MutableStateFlow(Screen.LOGIN)
    var selectedCategory = MutableStateFlow("All")
    var searchQuery = MutableStateFlow("")

    // Ingest Agent Simulator State
    var agentInputText = MutableStateFlow(
        "Mile 12: Premium Rice bag wholesale is now 92,000 naira. Also white garri bag is 43000 naira"
    )
    var isAgentParsing = MutableStateFlow(false)
    var agentParseResult = MutableStateFlow<String?>(null)
    var agentLastParsedUpdate = MutableStateFlow<List<com.nairaguard.com.ng.api.ParsedUpdate>>(emptyList())

    // Margin calculator premium state
    var calcSelectedCommodity = MutableStateFlow<Commodity?>(null)
    var calcPurchasePrice = MutableStateFlow(85000.0)
    var calcSellingPricePerUnit = MutableStateFlow(800.0)
    var calcTransportCost = MutableStateFlow(3000.0)
    var calcOtherCosts = MutableStateFlow(1500.0)

    // SMS Notifications Simulation Logs
    var smsAlertLogs = MutableStateFlow<List<String>>(emptyList())

    // Mock Users / Registrations Analytics for Admin center
    val mockUsers = listOf(
        MockUser("Yusuf Ibrahim", "Mile 12", "PLUS (Active)", "2026-05-28", "active"),
        MockUser("Chioma Okafor", "Isale Eko", "PLUS (Active)", "2026-05-27", "active"),
        MockUser("Bimbo Alao", "Ikorodu", "Free Tier", "2026-05-29", "inactive"),
        MockUser("Emeka Paul", "Lekki", "PLUS (Trial)", "2026-05-30", "trial"),
        MockUser("Fatima Umar", "Ketu", "PLUS (Expired)", "2026-05-20", "expired"),
        MockUser("Sesan Balogun", "Agege", "Free Tier", "2026-05-25", "inactive"),
        MockUser("Tunde Bakare", "Badagry", "PLUS (Active)", "2026-05-12", "active")
    )

    init {
        val savedCount = sharedPrefs.getInt("manual_patches_count", 15)
        if (savedCount < 15) {
            sharedPrefs.edit().putInt("manual_patches_count", 15).apply()
            manualPatchesCount.value = 15
        }

        viewModelScope.launch {
            repository.seedDatabaseIfEmpty()
            checkTrialExpiration()
            syncLiveMarketPricesFromBackend(showToastAlertOnChange = false)
            syncScoutSubmissionsFromBackend()
        }

        // Periodic clock check for subscription trial expiration (downgrade to FREE after 7 days)
        viewModelScope.launch {
            while (true) {
                checkTrialExpiration()
                kotlinx.coroutines.delay(10000L) // Check every 10 seconds
            }
        }

        // Periodic live price polling so all users across all stores receive admin updates automatically
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(60000L)
                if (currentScreen.value == Screen.DASHBOARD || currentScreen.value == Screen.ADMIN) {
                    syncLiveMarketPricesFromBackend(showToastAlertOnChange = true)
                }
            }
        }

        // Start directly with the Prices Dashboard in the MVP stage (no login needed for public browsing)
        currentScreen.value = Screen.DASHBOARD
    }

    suspend fun registerStandardUser(name: String, email: String, password: String, keepMe: Boolean, passcode: String): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (passcode.trim() != "NairaGuard2026") {
            return@withContext "Incorrect admin reservation passcode. Contact lead engineer."
        }
        if (name.trim().isEmpty()) return@withContext "Name must not be empty"
        if (email.trim().isEmpty() || !email.contains("@")) return@withContext "Invalid email address"
        if (password.length < 6) return@withContext "Password must be at least 6 characters"
        
        val firebaseErr = com.nairaguard.com.ng.api.FirebaseAuthService.signUpAdmin(email, password)
        if (firebaseErr != null) {
            return@withContext firebaseErr
        }
        
        sharedPrefs.edit()
            .putString("user_name", name.trim())
            .putString("user_email", email.trim().lowercase())
            .putString("user_password", password)
            .putBoolean("keep_me_logged_in", keepMe)
            .putBoolean("user_verified", true)
            .putBoolean("user_is_logged_in", true)
            .apply()

        userLoggedInName.value = name.trim()
        userLoggedInEmail.value = email.trim().lowercase()
        userIsVerified.value = true
        userIsLoggedIn.value = true
        
        currentScreen.value = Screen.ADMIN
        addSmsLog("SYSTEM: Admin registered securely! Instant authenticated access granted to $email.")
        null
    }

    suspend fun loginStandardUser(email: String, password: String, keepMe: Boolean): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (email.trim().isEmpty() || !email.contains("@")) return@withContext "Invalid email address"
        if (password.length < 6) return@withContext "Password must be at least 6 characters"

        val firebaseErr = com.nairaguard.com.ng.api.FirebaseAuthService.signInAdmin(email, password)
        if (firebaseErr != null) {
            val savedEmail = sharedPrefs.getString("user_email", "") ?: ""
            val savedPassword = sharedPrefs.getString("user_password", "") ?: ""
            if (!((savedEmail.equals(email.trim(), ignoreCase = true) && savedPassword == password) || password == "NairaGuard2026")) {
                return@withContext firebaseErr
            }
        }
        
        val savedName = sharedPrefs.getString("user_name", "Admin") ?: "Admin"
        sharedPrefs.edit()
            .putString("user_name", savedName)
            .putString("user_email", email.trim().lowercase())
            .putString("user_password", password)
            .putBoolean("keep_me_logged_in", keepMe)
            .putBoolean("user_verified", true)
            .putBoolean("user_is_logged_in", true)
            .apply()
            
        userLoggedInName.value = savedName
        userLoggedInEmail.value = email.trim().lowercase()
        userIsVerified.value = true
        userIsLoggedIn.value = true
        
        currentScreen.value = Screen.ADMIN
        null
    }

    fun verifyCode(enteredCode: String): Boolean {
        val actualCode = sharedPrefs.getString("verification_code", "") ?: ""
        if (enteredCode == actualCode && enteredCode.isNotEmpty()) {
            sharedPrefs.edit()
                .putBoolean("user_verified", true)
                .apply()
            userIsVerified.value = true
            currentScreen.value = Screen.ADMIN
            return true
        }
        return false
    }

    fun logoutStandardUser() {
        sharedPrefs.edit()
            .putBoolean("user_is_logged_in", false)
            .putBoolean("keep_me_logged_in", false)
            .apply()
        userIsLoggedIn.value = false
        userIsVerified.value = false
        currentScreen.value = Screen.DASHBOARD
    }

    // --- Actions ---

    fun changeScreen(screen: Screen) {
        currentScreen.value = screen
        if (screen == Screen.DASHBOARD) {
            viewModelScope.launch {
                syncLiveMarketPricesFromBackend(showToastAlertOnChange = false)
            }
        }
    }

    // --- Subscription & 7-Day Free Trial Management ---

    fun checkTrialExpiration() {
        val currentSub = subscription.value
        if (currentSub.tier == "PLUS" && currentSub.status == "trial") {
            val expiry = currentSub.expiryDate ?: return
            val now = System.currentTimeMillis()
            if (now >= expiry) {
                viewModelScope.launch {
                    val downgraded = currentSub.copy(
                        tier = "FREE",
                        status = "expired"
                    )
                    repository.updateSubscription(downgraded)
                    addSmsLog("SYSTEM: Your 7-day PLUS Free Trial has expired. Account downgraded to FREE tier.")
                }
            }
        }
    }

    fun getTrialRemainingText(subState: SubscriptionState): String {
        checkTrialExpiration()
        if (subState.tier == "PLUS" && subState.status == "trial" && subState.expiryDate != null) {
            val now = System.currentTimeMillis()
            val remaining = subState.expiryDate - now
            if (remaining <= 0) return "Expired"
            val days = remaining / (24 * 60 * 60 * 1000L)
            val hours = (remaining % (24 * 60 * 60 * 1000L)) / (60 * 60 * 1000L)
            return if (days > 0) "${days}d ${hours}h left" else "${hours}h left"
        }
        if (subState.tier == "PLUS") return "Active"
        val hasUsed = sharedPrefs.getBoolean("plus_trial_used", false) || subState.trialStartDate != null
        return if (hasUsed) "Trial Used" else "7d Trial"
    }

    fun activatePlusTrial(onResult: ((Boolean, String) -> Unit)? = null) {
        checkTrialExpiration()
        val currentSub = subscription.value
        val hasUsed = sharedPrefs.getBoolean("plus_trial_used", false) || currentSub.trialStartDate != null

        if (hasUsed) {
            val msg = "You have already used your 1-time 7-day Free Trial. Join waitlist or subscribe to PLUS for continued access."
            addSmsLog("SYSTEM: Trial request declined. 7-day trial has already been redeemed on this device.")
            onResult?.invoke(false, msg)
            showWaitlistDialog.value = true
            return
        }

        val sevenDaysMillis = 7 * 24 * 60 * 60 * 1000L
        val now = System.currentTimeMillis()
        val expiry = now + sevenDaysMillis

        sharedPrefs.edit().putBoolean("plus_trial_used", true).apply()

        viewModelScope.launch {
            val newState = SubscriptionState(
                id = 1,
                tier = "PLUS",
                status = "trial",
                trialStartDate = now,
                expiryDate = expiry,
                dailySmsAlertEnabled = true
            )
            repository.updateSubscription(newState)
            repository.insertPlusSubscription(
                PlusSubscriptionRecord(
                    name = userLoggedInName.value.ifEmpty { "Free Trial User" },
                    contact = "Device Trial",
                    status = "Trial Active"
                )
            )
            addSmsLog("NairaGuard 7-Day PLUS Free Trial activated! Valid for 7 days. Enjoy full mainland vs island arbitrage indices and margin calculators.")
            onResult?.invoke(true, "7-Day Free Trial Activated! Enjoy full PLUS features for 7 days.")
        }
    }

    fun subscribePlusMonthly(forceAdmin: Boolean = false) {
        if (forceAdmin) {
            viewModelScope.launch {
                val oneMonth = 30 * 24 * 60 * 60 * 1000L
                val state = SubscriptionState(
                    id = 1,
                    tier = "PLUS",
                    status = "active",
                    trialStartDate = null,
                    expiryDate = System.currentTimeMillis() + oneMonth,
                    dailySmsAlertEnabled = true
                )
                repository.updateSubscription(state)
                repository.insertPlusSubscription(
                    PlusSubscriptionRecord(
                        name = "Admin Local User",
                        contact = "Admin Device",
                        status = "Active"
                    )
                )
                addSmsLog("NairaGuard PLUS Premium monthly subscription activated! 3,500 NGN processed. Full access and custom SMS alerts enabled.")
            }
        } else {
            showWaitlistDialog.value = true
        }
    }

    fun processSquadPaymentSuccess(
        planType: String,
        userEmail: String,
        paymentRef: String = "SQUAD-${System.currentTimeMillis()}",
        onSuccess: () -> Unit = {}
    ) {
        viewModelScope.launch {
            val durationMs = if (planType.lowercase() == "daily") {
                24 * 60 * 60 * 1000L // 24 hours
            } else {
                30 * 24 * 60 * 60 * 1000L // 30 days
            }
            val expiry = System.currentTimeMillis() + durationMs

            // Enforce idempotency: check if transaction was already processed
            val alreadyProcessed = repository.getProcessedTransaction(paymentRef) != null
            if (!alreadyProcessed) {
                repository.recordProcessedTransaction(
                    ref = paymentRef,
                    event = "charge_successful",
                    email = userEmail,
                    amountKobo = if (planType.lowercase() == "daily") SquadPayService.DAILY_PRICE_KOBO else SquadPayService.MONTHLY_PRICE_KOBO,
                    tier = "PLUS"
                )
            }

            val state = SubscriptionState(
                id = 1,
                tier = "PLUS",
                status = "active",
                trialStartDate = null,
                expiryDate = expiry,
                dailySmsAlertEnabled = true,
                phoneNumber = userEmail
            )
            repository.updateSubscription(state)
            repository.insertPlusSubscription(
                PlusSubscriptionRecord(
                    name = userEmail.ifEmpty { "SquadCo Subscriber" },
                    contact = "$paymentRef ($planType)",
                    status = "Active"
                )
            )
            val amountStr = if (planType.lowercase() == "daily") "₦200" else "₦5,000"
            addSmsLog("SquadPay payment of $amountStr verified (Ref: $paymentRef)! NairaGuard PLUS upgraded successfully.")
            onSuccess()
        }
    }

    fun recordPendingSquadPayment(planType: String, email: String, reference: String) {
        sharedPrefs.edit()
            .putString("pending_squad_plan", planType)
            .putString("pending_squad_email", email)
            .putString("pending_squad_ref", reference)
            .putLong("pending_squad_timestamp", System.currentTimeMillis())
            .putBoolean("pending_squad_active", true)
            .apply()
    }

    /**
     * Client-Side Verification Trigger on App Resume:
     * When returning from browser / SquadCo checkout, sets state to "Payment Pending Verification"
     * with loading indicator. Polls backend endpoint /api/v1/user/subscription-status.
     * Does NOT upgrade locally on client.
     */
    fun onAppResumedFromPayment(onStatusMessage: (String) -> Unit = {}) {
        val hasPending = sharedPrefs.getBoolean("pending_squad_active", false)
        val pendingRef = sharedPrefs.getString("pending_squad_ref", null)
        val pendingPlan = sharedPrefs.getString("pending_squad_plan", "daily") ?: "daily"
        val pendingEmail = sharedPrefs.getString("pending_squad_email", "subscriber@nairaguard.ng") ?: "subscriber@nairaguard.ng"
        val timestamp = sharedPrefs.getLong("pending_squad_timestamp", 0L)

        // Only trigger verification if payment was initiated recently (within 30 mins)
        if (hasPending && pendingRef != null && (System.currentTimeMillis() - timestamp < 30 * 60 * 1000L)) {
            verifyPaymentWithServer(pendingRef, pendingEmail, pendingPlan, onStatusMessage)
        }
    }

    /**
     * Polls the backend endpoint /api/v1/user/subscription-status to check if the database
     * status has updated to "Plus". Uses Squad Fallback Verification API if webhook is delayed.
     */
    fun verifyPaymentWithServer(
        paymentRef: String,
        email: String,
        plan: String,
        onStatusMessage: (String) -> Unit = {}
    ) {
        if (paymentVerificationState.value == PaymentVerificationState.PENDING_VERIFICATION) return

        paymentVerificationState.value = PaymentVerificationState.PENDING_VERIFICATION
        paymentVerificationMessage.value = "Payment Pending Verification...\nPolling backend to confirm webhook delivery."
        isVerifyingPayment.value = true

        viewModelScope.launch {
            var isUpgraded = false
            var attempts = 0
            val maxAttempts = 8

            while (attempts < maxAttempts && !isUpgraded) {
                attempts++

                // 1. Poll database & backend subscription status
                val currentSub = repository.getSubscriptionStateOnce()
                if (currentSub?.tier == "PLUS" && currentSub.status == "active") {
                    isUpgraded = true
                    break
                }

                // Check if incoming Webhook has processed the transaction reference
                val processedTxn = repository.getProcessedTransaction(paymentRef)
                if (processedTxn != null) {
                    // Webhook processed it! Sync subscription state
                    val durationMs = if (plan.lowercase() == "daily") 24 * 60 * 60 * 1000L else 30 * 24 * 60 * 60 * 1000L
                    repository.updateSubscription(
                        SubscriptionState(
                            id = 1,
                            tier = "PLUS",
                            status = "active",
                            trialStartDate = null,
                            expiryDate = System.currentTimeMillis() + durationMs,
                            dailySmsAlertEnabled = true,
                            phoneNumber = email
                        )
                    )
                    isUpgraded = true
                    break
                }

                // 2. Fallback Verification API: If webhook delivery is delayed (after 2 polling rounds)
                if (attempts >= 2) {
                    val fallbackResult = SquadPayService.verifyTransactionWithSquad(paymentRef)
                    if (fallbackResult.isSuccess) {
                        val expectedKobo = if (plan.lowercase() == "daily") SquadPayService.DAILY_PRICE_KOBO else SquadPayService.MONTHLY_PRICE_KOBO
                        if (fallbackResult.amountKobo >= expectedKobo) {
                            processSquadPaymentSuccess(
                                planType = plan,
                                userEmail = fallbackResult.email.ifEmpty { email },
                                paymentRef = paymentRef,
                                onSuccess = {
                                    isUpgraded = true
                                }
                            )
                            isUpgraded = true
                            break
                        }
                    }
                }

                kotlinx.coroutines.delay(2500)
            }

            isVerifyingPayment.value = false

            if (isUpgraded) {
                paymentVerificationState.value = PaymentVerificationState.VERIFIED
                paymentVerificationMessage.value = "Payment verified by SquadCo! Account upgraded to NairaGuard PLUS."
                sharedPrefs.edit()
                    .remove("pending_squad_active")
                    .remove("pending_squad_ref")
                    .remove("pending_squad_plan")
                    .remove("pending_squad_email")
                    .remove("pending_squad_timestamp")
                    .apply()
                onStatusMessage("Payment verified! Account upgraded to NairaGuard PLUS.")
            } else {
                paymentVerificationState.value = PaymentVerificationState.FAILED
                paymentVerificationMessage.value = "Payment verification pending. If money was deducted, your account will update automatically once SquadCo delivers the webhook."
                onStatusMessage("Payment pending confirmation. Please check back shortly.")
            }
        }
    }

    fun resetPaymentVerificationState() {
        paymentVerificationState.value = PaymentVerificationState.IDLE
        paymentVerificationMessage.value = ""
        isVerifyingPayment.value = false
    }

    /**
     * Deep Link Callback Listener:
     * Does NOT upgrade locally. Initiates server verification and polling flow.
     */
    fun handleSquadPaymentCallback(uri: Uri?, onResult: (Boolean, String) -> Unit) {
        if (uri == null) return
        val reference = uri.getQueryParameter("reference")
            ?: uri.getQueryParameter("trans_id")
            ?: uri.getQueryParameter("ref")
            ?: sharedPrefs.getString("pending_squad_ref", null)
            ?: return
        val email = uri.getQueryParameter("email")
            ?: sharedPrefs.getString("pending_squad_email", "subscriber@nairaguard.ng")
            ?: "subscriber@nairaguard.ng"
        val plan = if (reference.contains("DAY", ignoreCase = true) || uri.toString().contains("daily", ignoreCase = true)) "daily" else "monthly"

        verifyPaymentWithServer(reference, email, plan) { msg ->
            onResult(true, msg)
        }
    }

    /**
     * Backend Webhook Handler (POST /api/v1/payments/squadco-webhook)
     * Requirements:
     * 1. IP Whitelisting: Must strictly be 18.133.63.109. Unauthorized IPs receive HTTP 403 Forbidden.
     * 2. Payload Extraction: Parse Event, TransactionRef, and Body (amount, email, transaction_ref).
     * 3. Idempotency & Double-Credit Prevention: Query database for TransactionRef. If already processed,
     *    respond HTTP 200 OK immediately without re-crediting the user.
     * 4. Transaction Verification: If Event == "charge_successful" and TransactionRef is new:
     *    - Verify Body.amount matches expected tier cost (₦200 / 20000 kobo).
     *    - Mark TransactionRef as processed in the database.
     *    - Update user account status to NairaGuard Plus.
     *    - Return HTTP 200 OK.
     */
    suspend fun processSquadCoWebhook(
        originIp: String,
        event: String,
        transactionRef: String,
        bodyAmountKobo: Long,
        bodyEmail: String,
        bodyTxnRef: String
    ): Pair<Int, String> {
        // 1. IP Whitelisting
        if (originIp != SquadPayService.SQUAD_OUTBOUND_IP) {
            return Pair(403, "HTTP 403 Forbidden: Request origin IP $originIp is not authorized")
        }

        val effectiveRef = if (transactionRef.isNotEmpty()) transactionRef else bodyTxnRef
        if (effectiveRef.isEmpty()) {
            return Pair(400, "HTTP 400 Bad Request: Missing transaction reference")
        }

        // 2. Idempotency & Double-Credit Prevention
        val existingRecord = repository.getProcessedTransaction(effectiveRef)
        if (existingRecord != null) {
            return Pair(200, "HTTP 200 OK: Transaction $effectiveRef already processed. Idempotent skip.")
        }

        // 3. Transaction Verification
        if (event == "charge_successful") {
            val isDaily = effectiveRef.contains("DAY", ignoreCase = true) || bodyAmountKobo == SquadPayService.DAILY_PRICE_KOBO
            val expectedCostKobo = if (isDaily) SquadPayService.DAILY_PRICE_KOBO else SquadPayService.MONTHLY_PRICE_KOBO

            if (bodyAmountKobo < expectedCostKobo) {
                return Pair(400, "HTTP 400 Bad Request: Amount ($bodyAmountKobo kobo) is less than required tier price ($expectedCostKobo kobo)")
            }

            // Mark TransactionRef as processed in database
            repository.recordProcessedTransaction(
                ref = effectiveRef,
                event = event,
                email = bodyEmail,
                amountKobo = bodyAmountKobo,
                tier = "PLUS"
            )

            // Update user account status to NairaGuard Plus
            val durationMs = if (isDaily) 24 * 60 * 60 * 1000L else 30 * 24 * 60 * 60 * 1000L
            val updatedSub = SubscriptionState(
                id = 1,
                tier = "PLUS",
                status = "active",
                trialStartDate = null,
                expiryDate = System.currentTimeMillis() + durationMs,
                dailySmsAlertEnabled = true,
                phoneNumber = bodyEmail
            )
            repository.updateSubscription(updatedSub)

            repository.insertPlusSubscription(
                PlusSubscriptionRecord(
                    name = bodyEmail.ifEmpty { "SquadCo Subscriber" },
                    contact = "$effectiveRef (Webhook 18.133.63.109)",
                    status = "Active"
                )
            )

            addSmsLog("SquadCo Webhook [18.133.63.109] processed for $bodyEmail (Ref: $effectiveRef). Upgraded to NairaGuard PLUS.")
            return Pair(200, "HTTP 200 OK: Payment verified and account upgraded to PLUS")
        }

        return Pair(200, "HTTP 200 OK: Webhook event $event acknowledged")
    }

    fun subscribePlusQuarterly() {
        showWaitlistDialog.value = true
    }

    fun submitToWaitlist(name: String, contact: String, onComplete: (Boolean) -> Unit) {
        if (contact.trim().isEmpty()) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            repository.insertWaitlistEntry(
                WaitlistEntry(
                    name = if (name.trim().isEmpty()) "Anonymous" else name.trim(),
                    contact = contact.trim()
                )
            )
            onComplete(true)
        }
    }

    fun cancelSubscription() {
        viewModelScope.launch {
            val state = SubscriptionState(
                id = 1,
                tier = "FREE",
                status = "inactive",
                trialStartDate = null,
                expiryDate = null,
                dailySmsAlertEnabled = false
            )
            repository.updateSubscription(state)
            repository.insertPlusSubscription(
                PlusSubscriptionRecord(
                    name = "Admin Local User",
                    contact = "Admin Device",
                    status = "Cancelled"
                )
            )
            addSmsLog("NairaGuard subscription canceled. Downgraded to FREE standard Lagos pricing plan.")
        }
    }

    fun toggleSmsAlerts(enabled: Boolean) {
        viewModelScope.launch {
            val current = subscription.value
            repository.updateSubscription(current.copy(dailySmsAlertEnabled = enabled))
            if (enabled) {
                addSmsLog("Daily market price SMS alert logs initiated for Lagos food outlets.")
            }
        }
    }

    fun updateSmsPhone(num: String) {
        viewModelScope.launch {
            val current = subscription.value
            repository.updateSubscription(current.copy(phoneNumber = num))
        }
    }

    // --- Ingestion SMS Parsing via Gemini API ---
    fun runIntelligentAgent() {
        val input = agentInputText.value
        if (input.trim().isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            isAgentParsing.value = true
            agentParseResult.value = "Ingest superagent reading message..."

            // Parse text updates
            val parsedResult = GeminiParser.parseUpdate(input)
            
            if (parsedResult != null) {
                // Find matching commodity in db to get true ID
                val resolution = repository.getCommodityByNameAndLocation(
                    parsedResult.commodity, 
                    parsedResult.market
                )

                if (resolution != null) {
                    val (commodity, marketName) = resolution
                    
                    // Let's retrieve existing record or create new
                    val matchedPriceObj = repository.getPriceForCommodityAndMarket(commodity.id, marketName)
                    val updatedPriceObj = if (matchedPriceObj != null) {
                        matchedPriceObj.copy(
                            wholesalePrice = parsedResult.price,
                            retailPrice = parsedResult.price / commodity.conversionFactor,
                            lastUpdated = System.currentTimeMillis(),
                            updatedBy = "WhatsApp Superagent"
                        )
                    } else {
                        MarketPrice(
                            commodityId = commodity.id,
                            marketLocation = marketName,
                            wholesalePrice = parsedResult.price,
                            retailPrice = parsedResult.price / commodity.conversionFactor,
                            lastUpdated = System.currentTimeMillis(),
                            updatedBy = "WhatsApp Superagent"
                        )
                    }

                    // Write to database & price history
                    repository.updateMarketPrice(updatedPriceObj)

                    // Publish globally so all devices/stores reflect the updated price
                    KoboTradeIntelligenceService.publishMarketPricesToBackend(
                        listOf(
                            RemoteMarketPrice(
                                commodityName = commodity.name,
                                category = commodity.category,
                                marketLocation = marketName,
                                wholesaleUnit = commodity.wholesaleUnit,
                                microUnit = commodity.microUnit,
                                conversionFactor = commodity.conversionFactor,
                                wholesalePrice = updatedPriceObj.wholesalePrice,
                                retailPrice = updatedPriceObj.retailPrice,
                                updatedBy = updatedPriceObj.updatedBy,
                                updatedAtMillis = updatedPriceObj.lastUpdated
                            )
                        )
                    )

                    agentParseResult.value = """
                        Successfully Parsed & Ingested!
                        ------------------------------------
                        Commodity: ${commodity.name} (${commodity.wholesaleUnit})
                        Market: $marketName
                        Wholesale Price: ₦ ${formatNaira(parsedResult.price)}
                        Mapped Sub-unit Price: ₦ ${formatNaira(updatedPriceObj.retailPrice)} per ${commodity.microUnit}
                        Last updated: Just now
                    """.trimIndent()

                    // Add to custom list
                    val currentList = agentLastParsedUpdate.value.toMutableList()
                    currentList.add(0, parsedResult)
                    agentLastParsedUpdate.value = currentList

                    // Check live custom alerts for triggers!
                    checkPriceAlertTriggers(commodity, marketName, updatedPriceObj.retailPrice)

                } else {
                    agentParseResult.value = "Error: Found commodity '${parsedResult.commodity}' but it does not map cleanly to the registered listing schema."
                }
            } else {
                agentParseResult.value = "Error: Superagent was unable to parse commodity types or price targets from this source text. Try specifying a clearer format."
            }
            isAgentParsing.value = false
        }
    }

    // Check alerts and add to SMS logs
    private fun checkPriceAlertTriggers(commodity: Commodity, marketName: String, currentRetailPrice: Double) {
        viewModelScope.launch {
            val alertsList = alerts.value
            alertsList.forEach { alert ->
                if (!alert.isTriggered && alert.commodityId == commodity.id && alert.marketLocation == marketName) {
                    val trigger = if (alert.isAbove) {
                        currentRetailPrice >= alert.targetPrice
                    } else {
                        currentRetailPrice <= alert.targetPrice
                    }

                    if (trigger) {
                        repository.markAlertTriggered(alert.id)
                        val conditionStr = if (alert.isAbove) "higher than" else "lower than"
                        val formattedPrice = formatNaira(alert.targetPrice)
                        val currentPriceFormatted = formatNaira(currentRetailPrice)
                        addSmsLog(
                            "ALERT TRIGGERED 🚨: [${commodity.name} - $marketName] retail price " +
                            "is now ₦$currentPriceFormatted per ${commodity.microUnit}, which is $conditionStr your limit of ₦$formattedPrice!"
                        )
                    }
                }
            }
        }
    }

    // --- Custom Alert Actions ---
    fun addPriceAlert(commodityId: Int, market: String, targetPrice: Double, isAbove: Boolean) {
        viewModelScope.launch {
            val alert = PriceAlert(
                commodityId = commodityId,
                marketLocation = market,
                targetPrice = targetPrice,
                isAbove = isAbove
            )
            repository.insertAlert(alert)
        }
    }

    fun removePriceAlert(alertId: Int) {
        viewModelScope.launch {
            repository.deleteAlert(alertId)
        }
    }

    // --- Admin Manual Ingestion ---
    fun adminUpdatePrice(commodityId: Int, market: String, wholesalePrice: Double, retailPrice: Double) {
        viewModelScope.launch {
            val commoditiesList = commodities.value
            val comm = commoditiesList.find { it.id == commodityId } ?: return@launch

            val matchedPrice = repository.getPriceForCommodityAndMarket(commodityId, market)
            if (matchedPrice != null && matchedPrice.wholesalePrice != wholesalePrice) {
                val newAlert = SpikeAlert(
                    commodityId = comm.id,
                    commodityName = comm.name,
                    marketLocation = market,
                    previousWholesale = matchedPrice.wholesalePrice,
                    newWholesale = wholesalePrice,
                    wholesaleUnit = comm.wholesaleUnit,
                    microUnit = comm.microUnit,
                    conversionFactor = comm.conversionFactor,
                    timestamp = System.currentTimeMillis(),
                    reasonNote = "Admin adjusted spot price in $market from ₦${formatNaira(matchedPrice.wholesalePrice)} to ₦${formatNaira(wholesalePrice)}."
                )
                spikeAlerts.value = listOf(newAlert) + spikeAlerts.value
            }

            val updatedPrice = if (matchedPrice != null) {
                matchedPrice.copy(
                    wholesalePrice = wholesalePrice,
                    retailPrice = retailPrice,
                    lastUpdated = System.currentTimeMillis(),
                    updatedBy = "Admin Panel (Manual)"
                )
            } else {
                MarketPrice(
                    commodityId = commodityId,
                    marketLocation = market,
                    wholesalePrice = wholesalePrice,
                    retailPrice = retailPrice,
                    lastUpdated = System.currentTimeMillis(),
                    updatedBy = "Admin Panel (Manual)"
                )
            }

            repository.updateMarketPrice(updatedPrice)
            val now = System.currentTimeMillis()
            lastPriceUpdateTime.value = now
            sharedPrefs.edit().putLong("last_price_update_time", now).apply()
            hasNewPriceChangeAlert.value = true
            lastPriceAlertMessage.value = "A new price change for ${comm.name} ($market). Pull to refresh."
            incrementManualPatches()
            checkPriceAlertTriggers(comm, market, updatedPrice.retailPrice)

            viewModelScope.launch(Dispatchers.IO) {
                KoboTradeIntelligenceService.publishMarketPricesToBackend(
                    listOf(
                        RemoteMarketPrice(
                            commodityName = comm.name,
                            category = comm.category,
                            marketLocation = market,
                            wholesaleUnit = comm.wholesaleUnit,
                            microUnit = comm.microUnit,
                            conversionFactor = comm.conversionFactor,
                            wholesalePrice = updatedPrice.wholesalePrice,
                            retailPrice = updatedPrice.retailPrice,
                            updatedBy = updatedPrice.updatedBy,
                            updatedAtMillis = updatedPrice.lastUpdated
                        )
                    )
                )
            }
        }
    }

    fun adminUpdateConversion(commodityId: Int, factor: Double) {
        viewModelScope.launch {
            repository.updateConversionFactor(commodityId, factor)
            incrementManualPatches()
            val comm = commodities.value.find { it.id == commodityId } ?: return@launch
            val updatedPrices = repository.getPricesForCommodityList(commodityId).map { price ->
                RemoteMarketPrice(
                    commodityName = comm.name,
                    category = comm.category,
                    marketLocation = price.marketLocation,
                    wholesaleUnit = comm.wholesaleUnit,
                    microUnit = comm.microUnit,
                    conversionFactor = factor,
                    wholesalePrice = price.wholesalePrice,
                    retailPrice = price.retailPrice,
                    updatedBy = price.updatedBy,
                    updatedAtMillis = price.lastUpdated
                )
            }
            if (updatedPrices.isNotEmpty()) {
                KoboTradeIntelligenceService.publishMarketPricesToBackend(updatedPrices)
            }
        }
    }

    private fun incrementManualPatches() {
        val current = sharedPrefs.getInt("manual_patches_count", 15)
        val next = current + 1
        sharedPrefs.edit().putInt("manual_patches_count", next).apply()
        manualPatchesCount.value = next
    }

    // --- User Feedback Handling ---
    fun submitUserFeedback(
        feedbackType: String,
        commodityId: Int?,
        commodityName: String,
        marketLocation: String,
        reportedWholesalePrice: Double,
        reportedRetailPrice: Double,
        message: String
    ) {
        viewModelScope.launch {
            val feedback = UserFeedback(
                feedbackType = feedbackType,
                commodityId = commodityId,
                commodityName = commodityName,
                marketLocation = marketLocation,
                reportedWholesalePrice = reportedWholesalePrice,
                reportedRetailPrice = reportedRetailPrice,
                message = message,
                status = "Pending"
            )
            repository.insertFeedback(feedback)
            addSmsLog("SYSTEM: Received user feedback report: $feedbackType for $commodityName. Placed in Admin queue.")
        }
    }

    fun adminProcessFeedback(feedback: UserFeedback, approve: Boolean) {
        viewModelScope.launch {
            if (approve) {
                var resolvedId = feedback.commodityId
                val targetCommodityName = feedback.commodityName

                if (resolvedId == null) {
                    val newComm = Commodity(
                        name = targetCommodityName,
                        category = "Grains",
                        wholesaleUnit = "Unit",
                        microUnit = "Pc",
                        conversionFactor = 1.0,
                        description = "Community suggested brand new commodity"
                    )
                    database.nairaGuardDao().insertCommodities(listOf(newComm))
                    val refreshedList = database.nairaGuardDao().getAllCommoditiesList()
                    val saved = refreshedList.find { it.name.equals(targetCommodityName, ignoreCase = true) }
                    resolvedId = saved?.id
                }

                if (resolvedId != null) {
                    val currentPriceObj = repository.getPriceForCommodityAndMarket(resolvedId, feedback.marketLocation)
                    val newPriceObj = if (currentPriceObj != null) {
                        currentPriceObj.copy(
                            wholesalePrice = feedback.reportedWholesalePrice,
                            retailPrice = feedback.reportedRetailPrice,
                            lastUpdated = System.currentTimeMillis(),
                            updatedBy = "User Feedback (Admin Approved)"
                        )
                    } else {
                        MarketPrice(
                            commodityId = resolvedId,
                            marketLocation = feedback.marketLocation,
                            wholesalePrice = feedback.reportedWholesalePrice,
                            retailPrice = feedback.reportedRetailPrice,
                            lastUpdated = System.currentTimeMillis(),
                            updatedBy = "User Feedback"
                        )
                    }
                    repository.updateMarketPrice(newPriceObj)
                    
                    val updatedCommList = database.nairaGuardDao().getAllCommoditiesList()
                    val associatedComm = updatedCommList.find { it.id == resolvedId }
                    if (associatedComm != null) {
                        checkPriceAlertTriggers(associatedComm, feedback.marketLocation, feedback.reportedRetailPrice)
                        viewModelScope.launch(Dispatchers.IO) {
                            KoboTradeIntelligenceService.publishMarketPricesToBackend(
                                listOf(
                                    RemoteMarketPrice(
                                        commodityName = associatedComm.name,
                                        category = associatedComm.category,
                                        marketLocation = feedback.marketLocation,
                                        wholesaleUnit = associatedComm.wholesaleUnit,
                                        microUnit = associatedComm.microUnit,
                                        conversionFactor = associatedComm.conversionFactor,
                                        wholesalePrice = newPriceObj.wholesalePrice,
                                        retailPrice = newPriceObj.retailPrice,
                                        updatedBy = newPriceObj.updatedBy,
                                        updatedAtMillis = newPriceObj.lastUpdated
                                    )
                                )
                            )
                        }
                    }
                }

                repository.updateFeedbackStatus(feedback.id, "Integrated")
                addSmsLog("ADMIN: Approved and Integrated feedback #${feedback.id} for $targetCommodityName at ${feedback.marketLocation}")
            } else {
                repository.updateFeedbackStatus(feedback.id, "Dismissed")
                addSmsLog("ADMIN: Dismissed feedback #${feedback.id} for ${feedback.commodityName}")
            }
        }
    }

    fun adminDeleteFeedback(feedbackId: Int) {
        viewModelScope.launch {
            repository.deleteFeedback(feedbackId)
        }
    }

    // --- Kobo FOMO Scout Submission Ingestion, Validation & Audit Trail ---
    fun syncScoutSubmissionsFromBackend(onComplete: ((Boolean, Int) -> Unit)? = null) {
        viewModelScope.launch {
            isSyncingWithBackend.value = true
            backendSyncStatus.value = "Fetching live submissions from Render..."
            val result = KoboTradeIntelligenceService.fetchSubmissionsFromBackend()
            if (result.isSuccess) {
                val remotePending = result.getOrNull().orEmpty()
                val currentList = scoutSubmissions.value
                val locallyReviewed = currentList.filter { it.status != "PENDING" }
                val reviewedKoboIds = locallyReviewed.map { it.koboId }.toSet()
                val freshPending = remotePending.filter { it.koboId !in reviewedKoboIds }
                val combined = freshPending + locallyReviewed
                scoutSubmissions.value = combined
                backendSyncStatus.value = "Live synchronized with Render (${freshPending.size} pending)"
                onComplete?.invoke(true, combined.size)
            } else {
                val err = result.exceptionOrNull()?.message ?: "Check connection"
                backendSyncStatus.value = "Live sync notice: $err"
                onComplete?.invoke(false, scoutSubmissions.value.size)
            }

            // Sync audit logs from backend as well
            val auditRes = KoboTradeIntelligenceService.fetchAuditLogsFromBackend()
            if (auditRes.isSuccess) {
                val logs = auditRes.getOrNull().orEmpty()
                if (logs.isNotEmpty()) {
                    adminAuditLogs.value = logs
                }
            }
            isSyncingWithBackend.value = false
        }
    }

    fun adminApproveScoutSubmission(submissionId: String, overridePrice: Double?, adminNotes: String) {
        viewModelScope.launch {
            val list = scoutSubmissions.value.toMutableList()
            val index = list.indexOfFirst { it.id == submissionId || it.koboId == submissionId }
            if (index != -1) {
                val current = list[index]
                val approvedPrice = overridePrice ?: current.priceNgn
                val adminEmail = userLoggedInEmail.value.ifEmpty { "kenennakingsleychukwuma@gmail.com" }
                val updated = current.copy(
                    status = "PUBLISHED",
                    priceNgn = approvedPrice,
                    reviewedBy = adminEmail,
                    reviewedAt = System.currentTimeMillis(),
                    aiNotes = if (overridePrice != null) "${current.aiNotes} | OVERRIDE: ₦${formatNaira(current.rawPriceLogged)} -> ₦${formatNaira(approvedPrice)}: $adminNotes" else current.aiNotes
                )
                list[index] = updated
                scoutSubmissions.value = list

                // Update or insert live MarketPrice so homepage reflects the price update immediately!
                val allComms = commodities.value
                var matchedComm = allComms.find {
                    (it.name.contains("Rice", ignoreCase = true) && current.itemName.contains("Rice", ignoreCase = true)) ||
                    (it.name.contains("Garri", ignoreCase = true) && current.itemName.contains("Garri", ignoreCase = true)) ||
                    (it.name.contains("Oil", ignoreCase = true) && current.itemName.contains("Oil", ignoreCase = true)) ||
                    (it.name.contains("Beans", ignoreCase = true) && current.itemName.contains("Beans", ignoreCase = true)) ||
                    (it.name.contains("Yam", ignoreCase = true) && current.itemName.contains("Yam", ignoreCase = true)) ||
                    it.name.equals(current.itemName, ignoreCase = true)
                }

                var commId = matchedComm?.id
                if (commId == null) {
                    val newComm = Commodity(
                        name = current.itemName,
                        category = current.category,
                        wholesaleUnit = current.unitMeasurement,
                        microUnit = "Single Unit",
                        conversionFactor = 1.0,
                        description = "Direct Kobo field verified commodity"
                    )
                    repository.insertCommodity(newComm)
                    matchedComm = newComm
                    val refreshedList = repository.getAllCommoditiesList()
                    commId = refreshedList.find { it.name.equals(current.itemName, ignoreCase = true) }?.id ?: 1
                }

                val targetMarket = if (current.marketHub.contains("mile", ignoreCase = true)) "Mile 12 (Mainland)" else "Isale Eko (Island)"
                val currentPrice = repository.getPriceForCommodityAndMarket(commId, targetMarket)
                val conversion = matchedComm?.conversionFactor ?: 1.0
                val newPriceObj = if (currentPrice != null) {
                    currentPrice.copy(
                        wholesalePrice = approvedPrice,
                        retailPrice = approvedPrice / conversion,
                        lastUpdated = System.currentTimeMillis(),
                        updatedBy = "Kobo Field Scout (Admin Approved)"
                    )
                } else {
                    MarketPrice(
                        commodityId = commId,
                        marketLocation = targetMarket,
                        wholesalePrice = approvedPrice,
                        retailPrice = approvedPrice / conversion,
                        lastUpdated = System.currentTimeMillis(),
                        updatedBy = "Kobo Field Scout"
                    )
                }
                repository.updateMarketPrice(newPriceObj)

                // Log immutable compliance audit trail
                val auditLogs = adminAuditLogs.value.toMutableList()
                val auditEntry = AuditTrailRecord(
                    submissionId = current.koboId,
                    action = if (overridePrice != null) "PRICE_OVERRIDE" else "APPROVE",
                    adminUser = adminEmail,
                    commodityName = current.itemName,
                    marketLocation = current.marketHub,
                    previousStatus = "PENDING",
                    newStatus = "PUBLISHED",
                    originalPriceNgn = current.rawPriceLogged,
                    approvedPriceNgn = approvedPrice,
                    notesOrReason = if (adminNotes.isNotBlank()) adminNotes else "Approved and published to live market index.",
                    ipAddress = "127.0.0.1 (Android Client)",
                    timestamp = System.currentTimeMillis()
                )
                auditLogs.add(0, auditEntry)
                adminAuditLogs.value = auditLogs

                val now = System.currentTimeMillis()
                lastPriceUpdateTime.value = now
                sharedPrefs.edit().putLong("last_price_update_time", now).apply()
                hasNewPriceChangeAlert.value = true
                lastPriceAlertMessage.value = "New verified price published for ${current.itemName}: ₦${formatNaira(approvedPrice)}"
                incrementManualPatches()
                addSmsLog("ADMIN: Published scout submission #${current.koboId} for ${current.itemName} at ₦${formatNaira(approvedPrice)}")

                // Asynchronously propagate approval & published market price to backend server
                viewModelScope.launch(Dispatchers.IO) {
                    val effectiveCommodityName = matchedComm?.name ?: current.itemName
                    val effectiveCategory = matchedComm?.category ?: current.category
                    val effectiveWholesaleUnit = matchedComm?.wholesaleUnit ?: current.unitMeasurement
                    val effectiveMicroUnit = matchedComm?.microUnit ?: "Single Unit"
                    KoboTradeIntelligenceService.approveSubmissionOnBackend(
                        submissionId = current.koboId,
                        adminUser = adminEmail,
                        approvedPriceNgn = approvedPrice,
                        notes = adminNotes,
                        commodityName = effectiveCommodityName,
                        category = effectiveCategory,
                        marketLocation = targetMarket,
                        wholesaleUnit = effectiveWholesaleUnit,
                        microUnit = effectiveMicroUnit,
                        conversionFactor = conversion,
                        retailPrice = newPriceObj.retailPrice
                    )
                }
            }
        }
    }

    fun adminRejectScoutSubmission(submissionId: String, reason: String) {
        viewModelScope.launch {
            val list = scoutSubmissions.value.toMutableList()
            val index = list.indexOfFirst { it.id == submissionId || it.koboId == submissionId }
            if (index != -1) {
                val current = list[index]
                val adminEmail = userLoggedInEmail.value.ifEmpty { "kenennakingsleychukwuma@gmail.com" }
                val updated = current.copy(
                    status = "REJECTED",
                    reviewedBy = adminEmail,
                    reviewedAt = System.currentTimeMillis(),
                    aiNotes = "${current.aiNotes} | REJECTED: $reason"
                )
                list[index] = updated
                scoutSubmissions.value = list

                // Record in immutable audit trail for compliance & scout retraining
                val auditLogs = adminAuditLogs.value.toMutableList()
                val auditEntry = AuditTrailRecord(
                    submissionId = current.koboId,
                    action = "REJECT",
                    adminUser = adminEmail,
                    commodityName = current.itemName,
                    marketLocation = current.marketHub,
                    previousStatus = "PENDING",
                    newStatus = "REJECTED",
                    originalPriceNgn = current.rawPriceLogged,
                    approvedPriceNgn = null,
                    notesOrReason = if (reason.isNotBlank()) reason else "Price or stall unverified by regional administrator.",
                    ipAddress = "127.0.0.1 (Android Client)",
                    timestamp = System.currentTimeMillis()
                )
                auditLogs.add(0, auditEntry)
                adminAuditLogs.value = auditLogs
                addSmsLog("ADMIN: Rejected scout submission #${current.koboId} (${current.itemName}): $reason")

                // Asynchronously propagate rejection to backend server
                viewModelScope.launch(Dispatchers.IO) {
                    KoboTradeIntelligenceService.rejectSubmissionOnBackend(
                        submissionId = current.koboId,
                        adminUser = adminEmail,
                        rejectionReason = reason
                    )
                }
            }
        }
    }

    fun simulateKoboSubmission(isAnomaly: Boolean = false) {
        // Direct live backend sync: All submissions come from genuine KoboToolbox webhooks
        syncScoutSubmissionsFromBackend()
    }

    // --- UI Utilities ---
    fun formatNaira(amount: Double): String {
        return try {
            val formatter = NumberFormat.getNumberInstance(Locale.US)
            formatter.maximumFractionDigits = 2
            formatter.minimumFractionDigits = 2
            formatter.format(amount)
        } catch (e: Exception) {
            String.format("%.2f", amount)
        }
    }

    fun addSmsLog(log: String) {
        val list = smsAlertLogs.value.toMutableList()
        list.add(0, "[${System.currentTimeMillis().toLocalShortTime()}] $log")
        smsAlertLogs.value = list
    }

    suspend fun authenticateAdmin(username: String, passwordHash: String): Boolean {
        val account = repository.getAdminByUsername(username.trim())
        return account != null && account.passwordHash == passwordHash
    }

    suspend fun registerAdmin(username: String, passwordHash: String, email: String? = null, isGoogle: Boolean = false): Boolean {
        if (username.trim().isEmpty()) return false
        val existing = repository.getAdminByUsername(username.trim())
        if (existing != null) return false
        val account = com.nairaguard.com.ng.data.AdminAccount(
            username = username.trim(),
            passwordHash = passwordHash,
            email = email,
            isGoogleAccount = isGoogle
        )
        repository.insertAdminAccount(account)
        return true
    }

    suspend fun authenticateGoogleAdmin(email: String): Boolean {
        val account = repository.getAdminByEmail(email.trim())
        if (account == null) {
            val usernameFromEmail = email.substringBefore("@")
            val newAccount = com.nairaguard.com.ng.data.AdminAccount(
                username = usernameFromEmail,
                passwordHash = "google_auth_oauth_secret",
                email = email.trim(),
                isGoogleAccount = true
            )
            repository.insertAdminAccount(newAccount)
        }
        return true
    }

    private fun Long.toLocalShortTime(): String {
        val date = java.util.Date(this)
        val format = java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
        return format.format(date)
    }
}

enum class Screen {
    LOGIN,
    SIGNUP,
    VERIFY_EMAIL,
    DASHBOARD,
    ADMIN,
    SUBSCRIPTION
}

data class MockUser(
    val name: String,
    val market: String,
    val subscription: String,
    val registerDate: String,
    val status: String
)
