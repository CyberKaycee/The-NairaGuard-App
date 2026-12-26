package com.nairaguard.com.ng.api

import android.util.Log
import com.nairaguard.com.ng.data.AuditTrailRecord
import com.nairaguard.com.ng.data.ScoutSubmissionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class RemoteMarketPrice(
    val commodityName: String,
    val category: String,
    val marketLocation: String,
    val wholesaleUnit: String,
    val microUnit: String,
    val conversionFactor: Double,
    val wholesalePrice: Double,
    val retailPrice: Double,
    val updatedBy: String,
    val updatedAtMillis: Long
)

object KoboTradeIntelligenceService {
    private const val TAG = "KoboTradeService"

    // Live Render production backend for real-time Kobo submissions
    const val LIVE_BACKEND_URL: String = "https://the-nairaguard-app.onrender.com"
    var baseUrl: String = LIVE_BACKEND_URL

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Formats raw market_hub values (e.g., 'isale_eko', 'mile_12') into human-readable market names.
     */
    fun formatMarketHubName(raw: String?): String {
        if (raw.isNullOrBlank()) return "Terminal Market"
        val clean = raw.replace('_', ' ').replace('-', ' ').trim()
        val words = clean.split(' ').filter { it.isNotBlank() }
            .joinToString(" ") { it.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase(Locale.getDefault()) else c.toString() } }
        return when {
            words.contains("Market", ignoreCase = true) -> words
            words.contains("Isale Eko", ignoreCase = true) -> "Isale Eko Market"
            words.contains("Mile 12", ignoreCase = true) -> "Mile 12 Market"
            words.contains("Bodija", ignoreCase = true) -> "Bodija Market"
            words.contains("Dawanau", ignoreCase = true) -> "Dawanau Market"
            words.contains("Mainland", ignoreCase = true) || words.contains("Island", ignoreCase = true) -> words
            else -> "$words Market"
        }
    }

    /**
     * Normalizes any market label to the two supported Lagos hubs so Room queries stay consistent.
     */
    fun normalizeMarketLocation(raw: String?): String {
        val clean = raw.orEmpty().trim()
        return if (
            clean.contains("island", ignoreCase = true) ||
            clean.contains("eko", ignoreCase = true) ||
            clean.contains("isale", ignoreCase = true) ||
            clean.contains("lekki", ignoreCase = true)
        ) {
            "Isale Eko (Island)"
        } else {
            "Mile 12 (Mainland)"
        }
    }

    /**
     * Fetches authoritative published commodity prices from the shared backend so all stores stay in sync.
     * Falls back gracefully to /v1/admin/submissions?status=PUBLISHED if /v1/market-prices returns 404.
     */
    suspend fun fetchLiveMarketPricesFromBackend(): Result<List<RemoteMarketPrice>> =
        withContext(Dispatchers.IO) {
            val primaryEndpoint = "$baseUrl/v1/market-prices"
            try {
                val request = Request.Builder()
                    .url(primaryEndpoint)
                    .get()
                    .addHeader("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful && body.trimStart().startsWith("{")) {
                        val json = JSONObject(body)
                        val array = json.optJSONArray("prices") ?: JSONArray()
                        val list = mutableListOf<RemoteMarketPrice>()
                        for (i in 0 until array.length()) {
                            val obj = array.getJSONObject(i)
                            val commodityName = obj.optString("commodity_name", "").trim()
                            val wholesalePrice = obj.optDouble("wholesale_price", 0.0)
                            if (commodityName.isEmpty() || wholesalePrice <= 0.0) continue

                            val conversion = obj.optDouble("conversion_factor", 1.0).let { if (it > 0.0) it else 1.0 }
                            val retailPrice = obj.optDouble("retail_price", wholesalePrice / conversion)
                                .let { if (it > 0.0) it else wholesalePrice / conversion }

                            list.add(
                                RemoteMarketPrice(
                                    commodityName = commodityName,
                                    category = obj.optString("category", "Grains").ifBlank { "Grains" },
                                    marketLocation = normalizeMarketLocation(obj.optString("market_location")),
                                    wholesaleUnit = obj.optString("wholesale_unit", "Unit").ifBlank { "Unit" },
                                    microUnit = obj.optString("micro_unit", "Single Unit").ifBlank { "Single Unit" },
                                    conversionFactor = conversion,
                                    wholesalePrice = wholesalePrice,
                                    retailPrice = retailPrice,
                                    updatedBy = obj.optString("updated_by", "Backend Live Feed").ifBlank { "Backend Live Feed" },
                                    updatedAtMillis = parseTimestampToMillis(obj.optString("updated_at"))
                                )
                            )
                        }
                        Log.d(TAG, "Fetched ${list.size} live market prices from $primaryEndpoint")
                        return@withContext Result.success(list)
                    }

                    if (response.code == 404) {
                        return@withContext fetchPublishedSubmissionsAsPricesFallback()
                    }
                    return@withContext Result.failure(Exception("HTTP ${response.code}: $body"))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Live market prices sync unavailable at $primaryEndpoint: ${e.message}")
                return@withContext Result.failure(e)
            }
        }

    private suspend fun fetchPublishedSubmissionsAsPricesFallback(): Result<List<RemoteMarketPrice>> =
        withContext(Dispatchers.IO) {
            val fallbackEndpoint = "$baseUrl/v1/admin/submissions?status=PUBLISHED"
            try {
                val request = Request.Builder()
                    .url(fallbackEndpoint)
                    .get()
                    .addHeader("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful || !body.trimStart().startsWith("{")) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}"))
                    }
                    val json = JSONObject(body)
                    val array = json.optJSONArray("submissions") ?: JSONArray()
                    val list = mutableListOf<RemoteMarketPrice>()
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        val name = obj.optString("item_name", "").trim()
                        val price = obj.optDouble("price_ngn", 0.0)
                        if (name.isEmpty() || price <= 0.0) continue
                        val tsStr = obj.optString("reviewed_at").ifBlank { obj.optString("submitted_at") }
                        list.add(
                            RemoteMarketPrice(
                                commodityName = name,
                                category = obj.optString("category", "Grains").ifBlank { "Grains" },
                                marketLocation = normalizeMarketLocation(obj.optString("market_hub")),
                                wholesaleUnit = obj.optString("unit_measurement", "Unit").ifBlank { "Unit" },
                                microUnit = "Single Unit",
                                conversionFactor = 1.0,
                                wholesalePrice = price,
                                retailPrice = price,
                                updatedBy = obj.optString("reviewed_by", "Kobo Field Scout").ifBlank { "Kobo Field Scout" },
                                updatedAtMillis = parseTimestampToMillis(tsStr)
                            )
                        )
                    }
                    Result.success(list)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * Publishes one or more admin-updated commodity prices to the shared backend database.
     */
    suspend fun publishMarketPricesToBackend(prices: List<RemoteMarketPrice>): Result<Boolean> =
        withContext(Dispatchers.IO) {
            if (prices.isEmpty()) return@withContext Result.success(true)
            val endpoint = "$baseUrl/v1/admin/market-prices"
            try {
                val itemsArray = JSONArray()
                prices.forEach { price ->
                    itemsArray.put(
                        JSONObject().apply {
                            put("commodity_name", price.commodityName)
                            put("category", price.category)
                            put("market_location", normalizeMarketLocation(price.marketLocation))
                            put("wholesale_unit", price.wholesaleUnit)
                            put("micro_unit", price.microUnit)
                            put("conversion_factor", price.conversionFactor)
                            put("wholesale_price", price.wholesalePrice)
                            put("retail_price", price.retailPrice)
                            put("updated_by", price.updatedBy)
                            put("updated_at", java.time.Instant.ofEpochMilli(price.updatedAtMillis).toString())
                        }
                    )
                }
                val payload = JSONObject().apply {
                    put("prices", itemsArray)
                }

                val request = Request.Builder()
                    .url(endpoint)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .addHeader("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        Log.d(TAG, "Published ${prices.size} price update(s) globally to $endpoint")
                        Result.success(true)
                    } else {
                        Log.w(TAG, "Publish market prices failed HTTP ${response.code}: $body")
                        Result.failure(Exception("HTTP ${response.code}: $body"))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Publish market prices failed: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Fetches live submissions from the backend server queue.
     * Hits https://the-nairaguard-app.onrender.com/v1/admin/pending-submissions
     */
    suspend fun fetchSubmissionsFromBackend(statusFilter: String? = null): Result<List<ScoutSubmissionRecord>> =
        withContext(Dispatchers.IO) {
            val endpoint = "$baseUrl/v1/admin/pending-submissions"

            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .get()
                    .addHeader("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}: $body"))
                    }

                    val json = JSONObject(body)
                    val array = json.optJSONArray("submissions") ?: JSONArray()
                    val list = mutableListOf<ScoutSubmissionRecord>()

                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        val rawMarket = obj.optString("market_hub", "Terminal Market")
                        val formattedMarket = formatMarketHubName(rawMarket)

                        val rawCat = obj.optString("category", "General")
                        val formattedCat = rawCat.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

                        val rawUnit = obj.optString("unit_measurement", "Unit")
                        val formattedUnit = rawUnit.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

                        val rawItem = obj.optString("item_name", "Item")
                        val formattedItem = rawItem.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

                        val priceVal = obj.optDouble("price_ngn", 0.0)
                        val rawPriceVal = if (obj.has("raw_price_logged") && !obj.isNull("raw_price_logged")) {
                            obj.optDouble("raw_price_logged", priceVal)
                        } else {
                            priceVal
                        }

                        val record = ScoutSubmissionRecord(
                            id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                            koboId = obj.optString("kobo_id", "FOMO-${System.currentTimeMillis()}"),
                            agentName = obj.optString("agent_name", "Field Scout"),
                            marketHub = formattedMarket,
                            stallName = obj.optString("stall_name", "General Stall"),
                            storeType = obj.optString("store_type", "Wholesale Store"),
                            merchantPhone = obj.optString("merchant_phone", ""),
                            category = formattedCat,
                            itemName = formattedItem,
                            unitMeasurement = formattedUnit,
                            priceNgn = priceVal,
                            rawPriceLogged = rawPriceVal,
                            geopoint = obj.optString("geopoint", ""),
                            isAnomaly = obj.optBoolean("anomaly_flagged", false),
                            aiNotes = obj.optString("ai_notes", "Live Kobo field submission awaiting admin review"),
                            status = obj.optString("status", "PENDING"),
                            submittedAt = parseTimestampToMillis(obj.optString("submitted_at")),
                            reviewedAt = if (obj.has("reviewed_at") && !obj.isNull("reviewed_at")) parseTimestampToMillis(obj.optString("reviewed_at")) else null,
                            reviewedBy = if (obj.has("reviewed_by") && !obj.isNull("reviewed_by")) obj.optString("reviewed_by") else null
                        )
                        list.add(record)
                    }

                    Log.d(TAG, "Successfully synced ${list.size} submissions from live backend ($endpoint)")
                    return@withContext Result.success(list)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Backend sync unavailable at $endpoint: ${e.message}")
                return@withContext Result.failure(e)
            }
        }

    /**
     * Fetches compliance audit trail logs from the backend.
     */
    suspend fun fetchAuditLogsFromBackend(): Result<List<AuditTrailRecord>> =
        withContext(Dispatchers.IO) {
            val endpoint = "$baseUrl/v1/admin/audit-logs"
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .get()
                    .addHeader("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}: $body"))
                    }

                    val json = JSONObject(body)
                    val array = json.optJSONArray("audit_logs") ?: JSONArray()
                    val list = mutableListOf<AuditTrailRecord>()

                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        val record = AuditTrailRecord(
                            id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                            submissionId = obj.optString("submission_id", ""),
                            action = obj.optString("action", "REVIEW"),
                            adminUser = obj.optString("admin_user", "Admin"),
                            commodityName = obj.optString("commodity_name", "Market Item"),
                            marketLocation = obj.optString("market_location", "Terminal Market"),
                            previousStatus = obj.optString("previous_status", "PENDING"),
                            newStatus = obj.optString("new_status", "REVIEWED"),
                            originalPriceNgn = obj.optDouble("original_price_ngn", 0.0),
                            approvedPriceNgn = if (obj.has("approved_price_ngn") && !obj.isNull("approved_price_ngn")) obj.optDouble("approved_price_ngn") else null,
                            notesOrReason = obj.optString("notes_or_reason", ""),
                            ipAddress = obj.optString("ip_address", "127.0.0.1"),
                            timestamp = parseTimestampToMillis(obj.optString("created_at", obj.optString("timestamp")))
                        )
                        list.add(record)
                    }

                    Log.d(TAG, "Successfully fetched ${list.size} audit trail logs from backend")
                    return@withContext Result.success(list)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Backend audit logs fetch unavailable: ${e.message}")
                return@withContext Result.failure(e)
            }
        }

    /**
     * Sends an approval request to the backend and attaches normalized price metadata.
     */
    suspend fun approveSubmissionOnBackend(
        submissionId: String,
        adminUser: String,
        approvedPriceNgn: Double?,
        notes: String?,
        commodityName: String? = null,
        category: String? = null,
        marketLocation: String? = null,
        wholesaleUnit: String? = null,
        microUnit: String? = null,
        conversionFactor: Double? = null,
        retailPrice: Double? = null
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val endpoint = "$baseUrl/v1/admin/approve-submission"
        try {
            val payload = JSONObject().apply {
                put("submission_id", submissionId)
                put("admin_user", adminUser)
                if (approvedPriceNgn != null) put("approved_price_ngn", approvedPriceNgn)
                if (notes != null) put("notes", notes)
                if (commodityName != null) put("commodity_name", commodityName)
                if (category != null) put("category", category)
                if (marketLocation != null) put("market_location", normalizeMarketLocation(marketLocation))
                if (wholesaleUnit != null) put("wholesale_unit", wholesaleUnit)
                if (microUnit != null) put("micro_unit", microUnit)
                if (conversionFactor != null) put("conversion_factor", conversionFactor)
                if (retailPrice != null) put("retail_price", retailPrice)
            }

            val request = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    Log.d(TAG, "Backend approval confirmed for $submissionId: $body")
                    Result.success(true)
                } else {
                    Result.failure(Exception("HTTP ${response.code}: $body"))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Backend approval call failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Sends a rejection request to the backend.
     */
    suspend fun rejectSubmissionOnBackend(
        submissionId: String,
        adminUser: String,
        rejectionReason: String
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val endpoint = "$baseUrl/v1/admin/reject-submission"
        try {
            val payload = JSONObject().apply {
                put("submission_id", submissionId)
                put("admin_user", adminUser)
                put("rejection_reason", rejectionReason)
            }

            val request = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    Log.d(TAG, "Backend rejection confirmed for $submissionId: $body")
                    Result.success(true)
                } else {
                    Result.failure(Exception("HTTP ${response.code}: $body"))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Backend rejection call failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Submits fresh raw field scout response to the backend Kobo webhook.
     */
    suspend fun submitKoboWebhookPayload(
        koboId: String,
        agentName: String,
        marketHub: String,
        stallName: String,
        merchantType: String,
        category: String,
        rawItemName: String,
        rawUnit: String,
        rawPrice: Long,
        geopoint: String
    ): Result<ScoutSubmissionRecord> = withContext(Dispatchers.IO) {
        val endpoint = "$baseUrl/v1/kobo-webhook"
        try {
            val payload = JSONObject().apply {
                put("_id", koboId)
                put("Field_Agent_Name", agentName)
                put("Market_Hub", marketHub)
                put("Merchant_Stall_Name", stallName)
                put("Type_of_Merchant", merchantType)
                put("Commodity_Category", category)
                put("Specific_Item_Name", rawItemName)
                put("Wholesale_Unit_Measurement", rawUnit)
                put("Wholesale_Price", rawPrice)
                put("start-geopoint", geopoint)
            }

            val request = Request.Builder()
                .url(endpoint)
                .addHeader("X-Kobo-Token", "nairaguard-kobo-secret-2026")
                .addHeader("Authorization", "Bearer nairaguard-kobo-secret-2026")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val json = JSONObject(body)
                    val subObj = json.optJSONObject("submission")
                    val record = ScoutSubmissionRecord(
                        koboId = koboId,
                        agentName = agentName,
                        marketHub = marketHub,
                        stallName = stallName,
                        category = category,
                        itemName = rawItemName,
                        unitMeasurement = rawUnit,
                        priceNgn = rawPrice.toDouble(),
                        rawPriceLogged = rawPrice.toDouble(),
                        geopoint = geopoint,
                        isAnomaly = false,
                        aiNotes = "Direct Kobo field submission awaiting admin review",
                        status = "PENDING",
                        submittedAt = System.currentTimeMillis()
                    )
                    Result.success(record)
                } else {
                    Result.failure(Exception("HTTP ${response.code}: $body"))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Backend webhook submission failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun parseTimestampToMillis(ts: String?): Long {
        if (ts.isNullOrBlank()) return System.currentTimeMillis()
        return try {
            java.time.Instant.parse(ts).toEpochMilli()
        } catch (e: Exception) {
            try {
                ts.toLong()
            } catch (e2: Exception) {
                System.currentTimeMillis()
            }
        }
    }
}
