package com.nairaguard.com.ng.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object SquadPayService {
    const val PUBLIC_KEY = "pk_46a30307bfe0041399d646ffefd9619dfc6e23fa"
    const val SECRET_KEY = "sk_46a30307bfe004139eb642f6e4d37ee7837544f8"

    // Official Squad Outbound IP for strict Webhook Whitelisting
    const val SQUAD_OUTBOUND_IP = "18.133.63.109"

    // Official SquadCo Payment Links
    const val DAILY_PAYMENT_LINK = "https://pay.squadco.com/nairaguard_plus_daily"
    const val MONTHLY_PAYMENT_LINK = "https://pay.squadco.com/nairaguard_technologies"
    const val DIRECT_PAYMENT_LINK = DAILY_PAYMENT_LINK

    // SquadCo Verify API Endpoint
    const val SQUAD_VERIFY_BASE_URL = "https://api.sqp.squadco.com/transaction/verify"

    // Backend Endpoints
    const val BACKEND_SUBSCRIPTION_STATUS_URL = "https://api.nairaguard.ng/api/v1/user/subscription-status"
    const val BACKEND_WEBHOOK_URL = "https://api.nairaguard.ng/api/v1/payments/squadco-webhook"

    const val DAILY_PRICE_NAIRA = 200.0
    const val DAILY_PRICE_KOBO = 20000L // 200 * 100

    const val MONTHLY_PRICE_NAIRA = 5000.0
    const val MONTHLY_PRICE_KOBO = 500000L // 5000 * 100

    const val APP_CALLBACK_URL = "nairaguard://payment-callback"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Directly launches the ₦200/day tier payment gateway.
     */
    fun launchDailyCheckoutDirect(context: Context): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DAILY_PAYMENT_LINK)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Builds payment URL or launches SquadCo gateway.
     * For daily plan, routes directly to https://pay.squadco.com/nairaguard_plus_daily.
     */
    fun launchSquadCheckout(
        context: Context, 
        planType: String, 
        userEmail: String,
        reference: String = "SQUAD-${if (planType.lowercase() == "daily") "DAY" else "MONTH"}-${System.currentTimeMillis()}"
    ): Boolean {
        val targetLink = if (planType.lowercase() == "daily") DAILY_PAYMENT_LINK else MONTHLY_PAYMENT_LINK
        return try {
            val amountKobo = if (planType.lowercase() == "daily") DAILY_PRICE_KOBO else MONTHLY_PRICE_KOBO
            val planLabel = if (planType.lowercase() == "daily") "NairaGuard PLUS (24h Daily Pass - ₦200)" else "NairaGuard PLUS (Monthly Pass - ₦5,000)"
            
            // Build checkout link with callback webhook/deep-link parameters
            val checkoutUri = Uri.parse(targetLink).buildUpon()
                .appendQueryParameter("email", userEmail.ifEmpty { "subscriber@nairaguard.ng" })
                .appendQueryParameter("amount", amountKobo.toString())
                .appendQueryParameter("currency_code", "NGN")
                .appendQueryParameter("desc", planLabel)
                .appendQueryParameter("reference", reference)
                .appendQueryParameter("callback_url", APP_CALLBACK_URL)
                .build()

            val intent = Intent(Intent.ACTION_VIEW, checkoutUri).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            // Fallback to direct link
            try {
                val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(targetLink)).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(fallbackIntent)
                true
            } catch (ex: Exception) {
                false
            }
        }
    }

    data class SquadVerifyResult(
        val isSuccess: Boolean,
        val transactionRef: String,
        val amountKobo: Long,
        val email: String,
        val message: String
    )

    /**
     * Fallback Verification API:
     * Calls Squad's official GET API endpoint (https://api.sqp.squadco.com/transaction/verify/{transaction_ref})
     * to verify payment status when Webhook delivery is delayed.
     */
    suspend fun verifyTransactionWithSquad(transactionRef: String): SquadVerifyResult = withContext(Dispatchers.IO) {
        try {
            val requestUrl = "$SQUAD_VERIFY_BASE_URL/$transactionRef"
            val request = Request.Builder()
                .url(requestUrl)
                .header("Authorization", "Bearer $SECRET_KEY")
                .header("Accept", "application/json")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                Log.d("SquadPayService", "Squad verify response [${response.code}]: $bodyStr")
                if (response.isSuccessful && bodyStr.isNotEmpty()) {
                    val json = JSONObject(bodyStr)
                    val status = json.optInt("status", -1)
                    val success = json.optBoolean("success", false)
                    val data = json.optJSONObject("data")

                    if ((status == 200 || success) && data != null) {
                        val txnStatus = data.optString("transaction_status", "")
                        val amount = data.optLong("transaction_amount", 0L)
                        val email = data.optString("email", "")
                        val ref = data.optString("transaction_ref", transactionRef)

                        if (txnStatus.equals("success", ignoreCase = true) || txnStatus.equals("approved", ignoreCase = true)) {
                            return@withContext SquadVerifyResult(
                                isSuccess = true,
                                transactionRef = ref,
                                amountKobo = amount,
                                email = email,
                                message = "Transaction successfully verified via SquadCo API."
                            )
                        } else {
                            return@withContext SquadVerifyResult(
                                isSuccess = false,
                                transactionRef = transactionRef,
                                amountKobo = amount,
                                email = email,
                                message = "Transaction status is $txnStatus"
                            )
                        }
                    }
                }
                SquadVerifyResult(
                    isSuccess = false,
                    transactionRef = transactionRef,
                    amountKobo = 0L,
                    email = "",
                    message = "SquadCo verify returned status ${response.code}"
                )
            }
        } catch (e: Exception) {
            Log.e("SquadPayService", "Error calling Squad verify API: ${e.message}", e)
            SquadVerifyResult(
                isSuccess = false,
                transactionRef = transactionRef,
                amountKobo = 0L,
                email = "",
                message = "Network error during SquadCo verification: ${e.message}"
            )
        }
    }

    /**
     * Queries backend endpoint /api/v1/user/subscription-status to check if database
     * status has updated to "Plus".
     */
    suspend fun pollBackendSubscriptionStatus(email: String): String? = withContext(Dispatchers.IO) {
        try {
            val url = Uri.parse(BACKEND_SUBSCRIPTION_STATUS_URL)
                .buildUpon()
                .appendQueryParameter("email", email)
                .build()
                .toString()

            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: ""
                    val json = JSONObject(body)
                    return@withContext json.optString("status", null)
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }
}
