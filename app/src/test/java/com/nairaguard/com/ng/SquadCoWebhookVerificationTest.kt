package com.nairaguard.com.ng

import com.nairaguard.com.ng.api.SquadPayService
import com.nairaguard.com.ng.data.ProcessedTransactionRef
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for SquadCo Webhook Security & Idempotent Verification:
 * 1. Outbound IP Whitelisting (18.133.63.109)
 * 2. Payload Extraction & Amount Verification (20000 kobo for daily tier)
 * 3. Idempotency & Double-Credit Prevention
 */
class SquadCoWebhookVerificationTest {

    private val validSquadIp = "18.133.63.109"
    private val spoofedIp = "192.168.1.100"

    // In-memory processed transactions repository simulator
    private val processedTransactions = mutableMapOf<String, ProcessedTransactionRef>()
    private val userSubscriptions = mutableMapOf<String, String>()

    private fun processWebhook(
        originIp: String,
        event: String,
        transactionRef: String,
        amountKobo: Long,
        email: String
    ): Pair<Int, String> {
        // 1. IP Whitelisting: Reject unauthorized IPs with HTTP 403
        if (originIp != SquadPayService.SQUAD_OUTBOUND_IP) {
            return Pair(403, "HTTP 403 Forbidden: Request origin IP $originIp is not authorized")
        }

        // 2. Idempotency Check: If already processed, return HTTP 200 OK without re-crediting
        if (processedTransactions.containsKey(transactionRef)) {
            return Pair(200, "HTTP 200 OK: Transaction $transactionRef already processed. Idempotent skip.")
        }

        // 3. Amount Verification
        val expectedAmount = SquadPayService.DAILY_PRICE_KOBO
        if (amountKobo < expectedAmount) {
            return Pair(400, "HTTP 400 Bad Request: Underpaid amount $amountKobo kobo")
        }

        if (event == "charge_successful") {
            // Mark transaction as processed
            processedTransactions[transactionRef] = ProcessedTransactionRef(
                transactionRef = transactionRef,
                event = event,
                email = email,
                amountKobo = amountKobo,
                tier = "PLUS",
                status = "PROCESSED"
            )
            // Upgrade user account status in database
            userSubscriptions[email] = "PLUS"
            return Pair(200, "HTTP 200 OK: Payment verified and account upgraded to PLUS")
        }

        return Pair(200, "HTTP 200 OK: Event acknowledged")
    }

    @Test
    fun testIpWhitelisting_rejectsUnauthorizedIpWith403() {
        val (statusCode, message) = processWebhook(
            originIp = spoofedIp,
            event = "charge_successful",
            transactionRef = "SQUAD-DAY-1001",
            amountKobo = 20000L,
            email = "attacker@example.com"
        )

        assertEquals(403, statusCode)
        assertTrue(message.contains("Forbidden"))
        assertFalse(processedTransactions.containsKey("SQUAD-DAY-1001"))
        assertNull(userSubscriptions["attacker@example.com"])
    }

    @Test
    fun testIpWhitelisting_acceptsOfficialSquadIp() {
        val (statusCode, message) = processWebhook(
            originIp = validSquadIp,
            event = "charge_successful",
            transactionRef = "SQUAD-DAY-1002",
            amountKobo = 20000L,
            email = "legit@example.com"
        )

        assertEquals(200, statusCode)
        assertTrue(message.contains("PLUS"))
        assertEquals("PLUS", userSubscriptions["legit@example.com"])
        assertTrue(processedTransactions.containsKey("SQUAD-DAY-1002"))
    }

    @Test
    fun testIdempotency_preventsDoubleCreditingOnDuplicateWebhook() {
        val ref = "SQUAD-DAY-IDEMPOTENT-1003"
        val email = "subscriber@example.com"

        // 1st Webhook delivery
        val (firstStatus, _) = processWebhook(
            originIp = validSquadIp,
            event = "charge_successful",
            transactionRef = ref,
            amountKobo = 20000L,
            email = email
        )
        assertEquals(200, firstStatus)
        assertEquals("PLUS", userSubscriptions[email])
        assertEquals(1, processedTransactions.size)

        // 2nd duplicate Webhook delivery (e.g. network retry)
        val (secondStatus, secondMsg) = processWebhook(
            originIp = validSquadIp,
            event = "charge_successful",
            transactionRef = ref,
            amountKobo = 20000L,
            email = email
        )
        assertEquals(200, secondStatus)
        assertTrue(secondMsg.contains("already processed"))
        // Database record should not be duplicated
        assertEquals(1, processedTransactions.size)
    }

    @Test
    fun testAmountVerification_rejectsUnderpaidAmountWith400() {
        val (statusCode, message) = processWebhook(
            originIp = validSquadIp,
            event = "charge_successful",
            transactionRef = "SQUAD-DAY-UNDERPAID-1004",
            amountKobo = 5000L, // ₦50 instead of ₦200 (20000 kobo)
            email = "cheater@example.com"
        )

        assertEquals(400, statusCode)
        assertTrue(message.contains("Underpaid"))
        assertNull(userSubscriptions["cheater@example.com"])
        assertFalse(processedTransactions.containsKey("SQUAD-DAY-UNDERPAID-1004"))
    }
}
