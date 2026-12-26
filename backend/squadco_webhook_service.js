/**
 * ==============================================================================
 * NairaGuard Payment Infrastructure: SquadCo Webhook & Verification Controller
 * ==============================================================================
 * 
 * Technical Requirements Implemented:
 * 1. IP Whitelisting:
 *    Validate that incoming requests originate strictly from Squad's outbound IP:
 *    18.133.63.109. Reject unauthorized IPs with HTTP 403 Forbidden.
 * 
 * 2. Payload Extraction:
 *    Parse Event, TransactionRef, and Body (amount, email, transaction_ref).
 * 
 * 3. Idempotency & Double-Credit Prevention:
 *    Query the database for TransactionRef. If the reference already exists and
 *    is marked processed, immediately respond with HTTP 200 OK without re-crediting.
 * 
 * 4. Transaction Verification:
 *    If Event == "charge_successful" and TransactionRef is new:
 *    - Verify Body.amount matches expected tier cost (₦200 / 20000 kobo).
 *    - Mark TransactionRef as processed in the database.
 *    - Update user account status to NairaGuard Plus.
 *    - Return HTTP 200 OK.
 * 
 * 5. Fallback Verification API:
 *    Queries Squad's official GET API (https://api.sqp.squadco.com/transaction/verify/{ref})
 *    with Secret Key when webhook delivery is delayed.
 * 
 * 6. Polling Endpoint:
 *    GET /api/v1/user/subscription-status?email=...
 * ==============================================================================
 */

const express = require('express');
const axios = require('axios');
const router = express.Router();

// Configuration & Secrets
const SQUAD_OUTBOUND_IP = '18.133.63.109';
const SQUAD_SECRET_KEY = process.env.SQUAD_SECRET_KEY || 'sk_46a30307bfe004139eb642f6e4d37ee7837544f8';
const SQUAD_VERIFY_BASE_URL = 'https://api.sqp.squadco.com/transaction/verify';

const TIER_PRICING_KOBO = {
    DAILY: 20000,    // ₦200 in kobo
    MONTHLY: 500000  // ₦5,000 in kobo
};

// Simulated Database Connection Interface (e.g., PostgreSQL / MySQL / SQLite)
const db = {
    /**
     * Finds existing processed transaction reference
     */
    findProcessedTransaction: async (transactionRef) => {
        // SQL: SELECT * FROM processed_transaction_refs WHERE transaction_ref = $1 LIMIT 1
        return global.__mockDb_processedRefs?.[transactionRef] || null;
    },

    /**
     * Stores processed transaction reference atomically
     */
    recordProcessedTransaction: async ({ transactionRef, event, email, amountKobo, tier }) => {
        // SQL: INSERT INTO processed_transaction_refs (transaction_ref, event, email, amount_kobo, tier, status, processed_at)
        //      VALUES ($1, $2, $3, $4, $5, 'PROCESSED', NOW())
        if (!global.__mockDb_processedRefs) global.__mockDb_processedRefs = {};
        global.__mockDb_processedRefs[transactionRef] = {
            transactionRef,
            event,
            email,
            amountKobo,
            tier,
            status: 'PROCESSED',
            processedAt: new Date().toISOString()
        };
        return true;
    },

    /**
     * Updates user subscription to PLUS
     */
    upgradeUserSubscription: async (email, tier, durationMs) => {
        // SQL: UPDATE users SET subscription_tier = $1, subscription_status = 'active', expiry_date = NOW() + INTERVAL '24 hours' WHERE email = $2
        if (!global.__mockDb_users) global.__mockDb_users = {};
        global.__mockDb_users[email] = {
            tier: tier || 'PLUS',
            status: 'Plus',
            expiryDate: new Date(Date.now() + durationMs).toISOString()
        };
        return true;
    },

    /**
     * Retrieves user subscription status
     */
    getUserSubscription: async (email) => {
        return global.__mockDb_users?.[email] || { status: 'Free', tier: 'FREE' };
    }
};

/**
 * Middleware: IP Whitelisting
 * Enforces requests strictly originate from Squad's outbound IP (18.133.63.109).
 */
function squadIpWhitelist(req, res, next) {
    const forwardedHeader = req.headers['x-forwarded-for'];
    const clientIp = forwardedHeader ? forwardedHeader.split(',')[0].trim() : req.socket.remoteAddress;

    // Normalize IPv6-mapped IPv4 (e.g. ::ffff:18.133.63.109)
    const normalizedIp = clientIp.replace(/^.*:/, '');

    if (normalizedIp !== SQUAD_OUTBOUND_IP) {
        console.warn(`[Security Alert] Rejected unauthorized Webhook attempt from IP: ${clientIp} (Expected: ${SQUAD_OUTBOUND_IP})`);
        return res.status(403).json({
            statusCode: 403,
            error: 'Forbidden',
            message: `Request origin IP ${clientIp} is not authorized. Strict SquadCo whitelisting enforced.`
        });
    }

    next();
}

/**
 * ----------------------------------------------------------------------------
 * 1. POST /api/v1/payments/squadco-webhook
 * Primary Webhook Handler
 * ----------------------------------------------------------------------------
 */
router.post('/squadco-webhook', squadIpWhitelist, async (req, res) => {
    try {
        const payload = req.body;
        console.log('[SquadCo Webhook] Received webhook payload:', JSON.stringify(payload));

        // Payload Extraction
        const event = payload.Event || payload.event;
        const transactionRef = payload.TransactionRef || payload.transaction_ref || payload.Body?.transaction_ref;
        const body = payload.Body || payload.data || {};
        const amountKobo = Number(body.amount || body.transaction_amount || 0);
        const email = body.email || body.customer_email || 'subscriber@nairaguard.ng';

        if (!transactionRef) {
            return res.status(400).json({
                statusCode: 400,
                error: 'Bad Request',
                message: 'Missing transaction_ref in webhook payload'
            });
        }

        // Idempotency & Double-Credit Prevention Check
        const existingTx = await db.findProcessedTransaction(transactionRef);
        if (existingTx) {
            console.log(`[Idempotency] Transaction ${transactionRef} already processed at ${existingTx.processedAt}. Responding 200 OK without re-crediting.`);
            return res.status(200).json({
                statusCode: 200,
                message: `Transaction ${transactionRef} already processed. Idempotent skip.`
            });
        }

        // Transaction Verification
        if (event === 'charge_successful') {
            const isDailyTier = transactionRef.toLowerCase().includes('day') || amountKobo === TIER_PRICING_KOBO.DAILY;
            const expectedCostKobo = isDailyTier ? TIER_PRICING_KOBO.DAILY : TIER_PRICING_KOBO.MONTHLY;

            // Verify Body.amount matches expected tier cost (₦200 / 20000 kobo)
            if (amountKobo < expectedCostKobo) {
                console.warn(`[Validation Failed] Transaction ${transactionRef} paid ${amountKobo} kobo, expected ${expectedCostKobo} kobo.`);
                return res.status(400).json({
                    statusCode: 400,
                    error: 'Bad Request',
                    message: `Underpaid transaction: Amount ${amountKobo} kobo is less than required tier price of ${expectedCostKobo} kobo.`
                });
            }

            // Mark TransactionRef as processed in database
            await db.recordProcessedTransaction({
                transactionRef,
                event,
                email,
                amountKobo,
                tier: 'PLUS'
            });

            // Update user account status to NairaGuard Plus
            const durationMs = isDailyTier ? 24 * 60 * 60 * 1000 : 30 * 24 * 60 * 60 * 1000;
            await db.upgradeUserSubscription(email, 'PLUS', durationMs);

            console.log(`[Success] User ${email} upgraded to NairaGuard Plus (Ref: ${transactionRef}, Amount: ${amountKobo} kobo).`);

            return res.status(200).json({
                statusCode: 200,
                message: 'Webhook processed successfully. User account upgraded to NairaGuard Plus.',
                data: {
                    transactionRef,
                    status: 'Plus',
                    amountKobo
                }
            });
        }

        // Acknowledge other event types
        return res.status(200).json({
            statusCode: 200,
            message: `Event ${event} acknowledged.`
        });

    } catch (err) {
        console.error('[SquadCo Webhook Error]', err);
        return res.status(500).json({
            statusCode: 500,
            error: 'Internal Server Error',
            message: err.message
        });
    }
});

/**
 * ----------------------------------------------------------------------------
 * 2. GET /api/v1/payments/fallback-verify/:transactionRef
 * Fallback Verification API
 * Calls Squad's GET API endpoint upon redirect return when webhook delivery is delayed
 * ----------------------------------------------------------------------------
 */
router.get('/fallback-verify/:transactionRef', async (req, res) => {
    const { transactionRef } = req.params;
    const { email } = req.query;

    try {
        console.log(`[Fallback Verify] Querying SquadCo API for transaction ${transactionRef}`);
        const response = await axios.get(`${SQUAD_VERIFY_BASE_URL}/${transactionRef}`, {
            headers: {
                Authorization: `Bearer ${SQUAD_SECRET_KEY}`,
                Accept: 'application/json'
            },
            timeout: 10000
        });

        const data = response.data;
        if (data && (data.status === 200 || data.success) && data.data) {
            const txnData = data.data;
            const txnStatus = (txnData.transaction_status || '').toLowerCase();
            const amountKobo = Number(txnData.transaction_amount || 0);
            const verifiedEmail = txnData.email || email || 'subscriber@nairaguard.ng';

            if (txnStatus === 'success' || txnStatus === 'approved') {
                // Check idempotency
                const existing = await db.findProcessedTransaction(transactionRef);
                if (!existing) {
                    await db.recordProcessedTransaction({
                        transactionRef,
                        event: 'charge_successful',
                        email: verifiedEmail,
                        amountKobo,
                        tier: 'PLUS'
                    });
                    const isDaily = transactionRef.toLowerCase().includes('day') || amountKobo === TIER_PRICING_KOBO.DAILY;
                    const durationMs = isDaily ? 24 * 60 * 60 * 1000 : 30 * 24 * 60 * 60 * 1000;
                    await db.upgradeUserSubscription(verifiedEmail, 'PLUS', durationMs);
                }

                return res.status(200).json({
                    statusCode: 200,
                    success: true,
                    status: 'Plus',
                    message: 'Transaction successfully verified via SquadCo API.'
                });
            }
        }

        return res.status(400).json({
            statusCode: 400,
            success: false,
            message: 'Transaction verification pending or not successful.'
        });

    } catch (error) {
        console.error('[Fallback Verify Error]', error.message);
        return res.status(502).json({
            statusCode: 502,
            success: false,
            message: `SquadCo API verification error: ${error.message}`
        });
    }
});

/**
 * ----------------------------------------------------------------------------
 * 3. GET /api/v1/user/subscription-status
 * Client-Side Polling Endpoint
 * ----------------------------------------------------------------------------
 */
router.get('/user/subscription-status', async (req, res) => {
    const email = req.query.email || 'subscriber@nairaguard.ng';
    const sub = await db.getUserSubscription(email);
    return res.status(200).json({
        statusCode: 200,
        email,
        status: sub.status || 'Free',
        tier: sub.tier || 'FREE',
        expiryDate: sub.expiryDate || null
    });
});

module.exports = {
    router,
    squadIpWhitelist,
    SQUAD_OUTBOUND_IP,
    TIER_PRICING_KOBO,
    db
};
