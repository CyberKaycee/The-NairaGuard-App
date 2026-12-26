package com.nairaguard.com.ng.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "commodities")
data class Commodity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val category: String,
    val wholesaleUnit: String, // e.g. "50kg Bag", "25L Jerrican"
    val microUnit: String,     // e.g. "Cup", "Derica", "Sachet", "Tuber"
    val conversionFactor: Double, // Number of microUnits in 1 wholesaleUnit (e.g. 64 cups in a bag)
    val description: String
)

@Entity(tableName = "market_prices")
data class MarketPrice(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val commodityId: Int,
    val marketLocation: String, // e.g. "Mile 12 (Mainland)", "Isale Eko (Island)"
    val wholesalePrice: Double, // Wholesale price in NGN
    val retailPrice: Double,    // Custom retail or auto-calculated (wholesalePrice / conversionFactor)
    val lastUpdated: Long = System.currentTimeMillis(),
    val updatedBy: String = "System" // "Initial Import", "Admin", "SMS Agent"
)

@Entity(tableName = "price_history")
data class PriceHistory(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val commodityId: Int,
    val marketLocation: String,
    val wholesalePrice: Double,
    val retailPrice: Double,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "price_alerts")
data class PriceAlert(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val commodityId: Int,
    val marketLocation: String,
    val targetPrice: Double, // Target retail or wholesale price to monitor
    val isAbove: Boolean,     // True to trigger when price is above, false when below
    val isTriggered: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "subscription_state")
data class SubscriptionState(
    @PrimaryKey val id: Int = 1, // Single-user local setting
    val tier: String = "FREE", // "FREE" or "PLUS"
    val status: String = "inactive", // "active", "trial", "expired"
    val trialStartDate: Long? = null,
    val expiryDate: Long? = null,
    val dailySmsAlertEnabled: Boolean = false,
    val phoneNumber: String = ""
)

@Entity(tableName = "user_feedback")
data class UserFeedback(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val feedbackType: String, // "Inaccuracy" or "Suggestion"
    val commodityId: Int?, // Nullable if suggesting a entirely new commodity
    val commodityName: String,
    val marketLocation: String,
    val reportedWholesalePrice: Double,
    val reportedRetailPrice: Double,
    val message: String,
    val status: String = "Pending", // "Pending", "Integrated", "Dismissed"
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "admin_accounts")
data class AdminAccount(
    @PrimaryKey val username: String,
    val passwordHash: String,
    val email: String? = null,
    val isGoogleAccount: Boolean = false
)

@Entity(tableName = "waitlist_entries")
data class WaitlistEntry(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val contact: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "plus_subscriptions_history")
data class PlusSubscriptionRecord(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val contact: String,
    val status: String, // "Active", "Cancelled", "Expired"
    val tier: String = "PLUS",
    val timestamp: Long = System.currentTimeMillis()
)

data class SpikeAlert(
    val id: String = java.util.UUID.randomUUID().toString(),
    val commodityId: Int,
    val commodityName: String,
    val marketLocation: String,
    val previousWholesale: Double,
    val newWholesale: Double,
    val wholesaleUnit: String,
    val microUnit: String,
    val conversionFactor: Double,
    val timestamp: Long = System.currentTimeMillis(),
    val reasonNote: String = "Admin price change recorded from market survey telemetry"
) {
    val diff: Double get() = newWholesale - previousWholesale
    val percentChange: Double get() = if (previousWholesale > 0) ((newWholesale - previousWholesale) / previousWholesale) * 100.0 else 0.0
    val isIncrease: Boolean get() = newWholesale >= previousWholesale
}

@Entity(tableName = "processed_transaction_refs")
data class ProcessedTransactionRef(
    @PrimaryKey val transactionRef: String,
    val event: String,
    val email: String,
    val amountKobo: Long,
    val tier: String = "PLUS",
    val status: String = "PROCESSED",
    val processedAt: Long = System.currentTimeMillis()
)

data class ScoutSubmissionRecord(
    val id: String = java.util.UUID.randomUUID().toString(),
    val koboId: String,
    val agentName: String,
    val marketHub: String,
    val stallName: String,
    val storeType: String = "Wholesale Store",
    val merchantPhone: String = "",
    val category: String,
    val itemName: String,
    val unitMeasurement: String,
    val priceNgn: Double,
    val rawPriceLogged: Double,
    val geopoint: String = "",
    val isAnomaly: Boolean = false,
    val aiNotes: String = "",
    val status: String = "PENDING", // "PENDING", "PUBLISHED", "REJECTED"
    val submittedAt: Long = System.currentTimeMillis(),
    val reviewedAt: Long? = null,
    val reviewedBy: String? = null
)

data class AuditTrailRecord(
    val id: String = java.util.UUID.randomUUID().toString(),
    val submissionId: String,
    val action: String, // "APPROVE", "REJECT", "PRICE_OVERRIDE"
    val adminUser: String,
    val commodityName: String = "",
    val marketLocation: String = "",
    val previousStatus: String,
    val newStatus: String,
    val originalPriceNgn: Double,
    val approvedPriceNgn: Double?,
    val notesOrReason: String,
    val ipAddress: String = "127.0.0.1",
    val timestamp: Long = System.currentTimeMillis()
)


