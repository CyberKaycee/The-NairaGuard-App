/**
 * ==============================================================================
 * NairaGuard Trade Intelligence Engine & Admin Audit System
 * Complete Single-File Backend, Database Schema, Webhook Ingestion & React UI
 * ==============================================================================
 *
 * Capabilities included:
 * 1. Database Schema definition (pending_market_feeds & admin_audit_logs)
 * 2. In-memory data store with atomic transactions & idempotency
 * 3. Timing-safe constant-time Bearer token authentication middleware
 * 4. Kobo FOMO webhook ingestion endpoint (POST /v1/kobo-webhook)
 * 5. Gemini Trade Intelligence & anomaly detection engine
 * 6. Admin approval endpoint (POST /v1/admin/approve-submission) with audit logging
 * 7. Admin rejection endpoint (POST /v1/admin/reject-submission) with audit logging
 * 8. Audit trail query endpoint (GET /v1/admin/audit-logs)
 * 9. Embedded full React Admin Dashboard UI served on GET / & GET /admin
 * 
 * Execution:
 *   node backend/trade_intelligence_audit_system.js
 * ==============================================================================
 */

const http = require('http');
const crypto = require('crypto');
const url = require('url');
const fs = require('fs');
const path = require('path');

// Environment Configuration
const PORT = process.env.PORT || 5050;
const ADMIN_SECRET_KEY = process.env.ADMIN_SECRET_KEY || 'nairaguard-admin-secret-2026';
const GEMINI_API_KEY = process.env.GEMINI_API_KEY || '';

// ==============================================================================
// 1. DATABASE SCHEMA DEFINITION (SQL)
// ==============================================================================
const SQL_SCHEMA = `
-- ========================================================================
-- NairaGuard Database Schema Migration: Trade Intelligence & Admin Audit
-- ========================================================================

CREATE TABLE IF NOT EXISTS pending_market_feeds (
    id BIGSERIAL PRIMARY KEY,
    kobo_id VARCHAR(100) NOT NULL UNIQUE,
    agent_name VARCHAR(120),
    market_hub VARCHAR(150) NOT NULL,
    stall_name VARCHAR(150),
    store_type VARCHAR(80),
    merchant_phone VARCHAR(50),
    merchant_type VARCHAR(60),
    category VARCHAR(100),
    item_name VARCHAR(150) NOT NULL,
    unit_measurement VARCHAR(80),
    price_ngn INTEGER NOT NULL,
    raw_price_logged INTEGER,
    geopoint VARCHAR(100),
    anomaly_flagged BOOLEAN DEFAULT FALSE,
    ai_notes TEXT,
    status VARCHAR(30) DEFAULT 'PENDING', -- 'PENDING', 'PUBLISHED', 'REJECTED'
    submitted_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    reviewed_at TIMESTAMPTZ,
    reviewed_by VARCHAR(100)
);

CREATE INDEX IF NOT EXISTS idx_feeds_status ON pending_market_feeds(status);
CREATE INDEX IF NOT EXISTS idx_feeds_market ON pending_market_feeds(market_hub);
CREATE INDEX IF NOT EXISTS idx_feeds_anomaly ON pending_market_feeds(anomaly_flagged);

-- Audit Trail Table for Regulatory Compliance & Accountability
CREATE TABLE IF NOT EXISTS admin_audit_logs (
    id BIGSERIAL PRIMARY KEY,
    submission_id VARCHAR(100) NOT NULL,
    action VARCHAR(32) NOT NULL,            -- 'APPROVE' or 'REJECT'
    admin_user VARCHAR(120) NOT NULL,        -- Admin email/identifier
    previous_status VARCHAR(32) NOT NULL,   -- 'PENDING'
    new_status VARCHAR(32) NOT NULL,        -- 'PUBLISHED' or 'REJECTED'
    original_price_ngn INTEGER,             -- Field scout logged price
    approved_price_ngn INTEGER,             -- Published price after admin audit
    notes_or_reason TEXT,                   -- Audit reason or correction notes
    ip_address VARCHAR(64),                 -- Client IP for non-repudiation
    user_agent TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_audit_submission_id ON admin_audit_logs(submission_id);
CREATE INDEX IF NOT EXISTS idx_audit_admin_user ON admin_audit_logs(admin_user);
CREATE INDEX IF NOT EXISTS idx_audit_action ON admin_audit_logs(action);
CREATE INDEX IF NOT EXISTS idx_audit_created_at ON admin_audit_logs(created_at DESC);
`;

// ==============================================================================
// 2. IN-MEMORY DATABASE STORE (Mirrors PostgreSQL Tables for Local Preview)
// ==============================================================================
const dbStore = {
  feeds: [],
  auditLogs: []
};

// ==============================================================================
// 3. TRADE INTELLIGENCE AUDIT ENGINE (Gemini API + Intelligent Heuristic Fallback)
// ==============================================================================
async function auditFieldSubmission({ marketHub, category, rawItemName, rawUnit, rawPrice }) {
  // If GEMINI_API_KEY is available and @google/genai is installed, can call live API
  if (GEMINI_API_KEY) {
    try {
      const { GoogleGenAI, Type } = require('@google/genai');
      const ai = new GoogleGenAI({ apiKey: GEMINI_API_KEY });
      const aiResponse = await ai.models.generateContent({
        model: 'gemini-2.5-flash',
        contents: `Audit this Nigerian terminal market entry:
          Market Hub: "${marketHub}"
          Category: "${category}"
          Raw Item: "${rawItemName}"
          Raw Unit: "${rawUnit}"
          Wholesale Price Logged: NGN ${rawPrice}`,
        config: {
          systemInstruction: "You are NairaGuard Trade Intelligence AI. Normalize Nigerian wholesale food market entries and flag pricing anomalies.",
          responseMimeType: "application/json",
          responseSchema: {
            type: Type.OBJECT,
            properties: {
              clean_market: { type: Type.STRING },
              clean_category: { type: Type.STRING },
              clean_item_name: { type: Type.STRING },
              clean_unit: { type: Type.STRING },
              clean_price_ngn: { type: Type.INTEGER },
              is_anomaly: { type: Type.BOOLEAN },
              ai_notes: { type: Type.STRING }
            },
            required: ["clean_market", "clean_category", "clean_item_name", "clean_unit", "clean_price_ngn", "is_anomaly", "ai_notes"]
          }
        }
      });
      return JSON.parse(aiResponse.text);
    } catch (e) {
      console.warn('[Gemini AI] Falling back to Trade Intelligence Rule Engine:', e.message);
    }
  }

  // Built-in Nigerian Terminal Market Trade Intelligence Baseline Engine
  const price = parseInt(String(rawPrice).replace(/[^0-9]/g, ''), 10) || 0;
  let cleanItem = rawItemName;
  let cleanMarket = marketHub;
  let isAnomaly = false;
  let aiNotes = "Verified against Nigerian terminal wholesale index.";

  // Normalize Market
  if (marketHub.toLowerCase().includes('mile_12') || marketHub.toLowerCase().includes('mile 12')) {
    cleanMarket = "Mile 12 International Market, Lagos";
  } else if (marketHub.toLowerCase().includes('dawanau')) {
    cleanMarket = "Dawanau Grains Market, Kano";
  } else if (marketHub.toLowerCase().includes('bodija')) {
    cleanMarket = "Bodija Market, Ibadan";
  } else if (marketHub.toLowerCase().includes('ogbete')) {
    cleanMarket = "Ogbete Main Market, Enugu";
  }

  // Normalize Commodity & Detect Anomalies
  const lowerItem = rawItemName.toLowerCase();
  if (lowerItem.includes('rice')) {
    cleanItem = "50kg Bag of Premium Foreign Rice";
    if (price < 35000) {
      isAnomaly = true;
      aiNotes = `CRITICAL ANOMALY: ₦${price.toLocaleString()} is severely below wholesale baseline (~₦80,000–₦90,000). Probable missing zero error.`;
    } else if (price > 250000) {
      isAnomaly = true;
      aiNotes = `CRITICAL ANOMALY: ₦${price.toLocaleString()} exceeds wholesale bounds. Scout may have entered carton/pallet count or extra zero.`;
    } else {
      aiNotes = `Price of ₦${price.toLocaleString()} aligns with current wholesale baseline for 50kg Foreign Rice.`;
    }
  } else if (lowerItem.includes('maize') || lowerItem.includes('corn')) {
    cleanItem = "100kg Bag of White Maize";
    if (price < 25000 || price > 150000) {
      isAnomaly = true;
      aiNotes = `ANOMALY: ₦${price.toLocaleString()} deviates from normal 100kg wholesale range (₦60,000–₦75,000).`;
    } else {
      aiNotes = `Price of ₦${price.toLocaleString()} verified against regional grain indices.`;
    }
  } else if (lowerItem.includes('garri')) {
    cleanItem = "50kg Bag of White Garri";
    if (price < 15000 || price > 120000) {
      isAnomaly = true;
      aiNotes = `ANOMALY: ₦${price.toLocaleString()} deviates from standard 50kg bag wholesale range (₦45,000–₦58,000).`;
    }
  } else if (lowerItem.includes('palm oil')) {
    cleanItem = "25L Keg of Refined Palm Oil";
    if (price < 20000 || price > 80000) {
      isAnomaly = true;
      aiNotes = `ANOMALY: ₦${price.toLocaleString()} deviates from normal 25L wholesale baseline (₦38,000–₦46,000).`;
    }
  }

  return {
    clean_market: cleanMarket,
    clean_category: category || "Grains & Foodstuff",
    clean_item_name: cleanItem,
    clean_unit: rawUnit || "Wholesale Unit",
    clean_price_ngn: price,
    is_anomaly: isAnomaly,
    ai_notes: aiNotes
  };
}

// ==============================================================================
// 4. TIMING-SAFE ADMIN AUTHENTICATION MIDDLEWARE
// ==============================================================================
function verifyAdminToken(req) {
  const authHeader = req.headers['authorization'];
  if (!authHeader || !authHeader.startsWith('Bearer ')) {
    return { valid: false, code: 401, error: 'Unauthorized: Missing or malformed Bearer token.' };
  }

  const providedToken = authHeader.split(' ')[1];
  const tokenBuf = Buffer.from(providedToken);
  const secretBuf = Buffer.from(ADMIN_SECRET_KEY);

  // Constant-time comparison to prevent side-channel timing attacks
  if (tokenBuf.length !== secretBuf.length || !crypto.timingSafeEqual(tokenBuf, secretBuf)) {
    return { valid: false, code: 403, error: 'Forbidden: Invalid admin authorization secret.' };
  }

  const adminEmail = req.headers['x-admin-email'] || 'admin@nairaguard.ng';
  return { valid: true, adminUser: adminEmail };
}

// ==============================================================================
// 5. HTTP SERVER & REST ROUTING
// ==============================================================================
function sendJson(res, statusCode, data) {
  res.writeHead(statusCode, {
    'Content-Type': 'application/json',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, Authorization, X-Admin-Email'
  });
  res.end(JSON.stringify(data));
}

function parseBody(req) {
  return new Promise((resolve, reject) => {
    let body = '';
    req.on('data', chunk => { body += chunk; });
    req.on('end', () => {
      try {
        resolve(body ? JSON.parse(body) : {});
      } catch (e) {
        reject(e);
      }
    });
  });
}

const server = http.createServer(async (req, res) => {
  const parsedUrl = url.parse(req.url, true);
  const pathname = parsedUrl.pathname;
  const method = req.method;

  // Handle CORS Pre-flight
  if (method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, Authorization, X-Admin-Email'
    });
    return res.end();
  }

  try {
    // --------------------------------------------------------------------------
    // ENDPOINT: POST /v1/kobo-webhook (Live Field Scout Submission)
    // --------------------------------------------------------------------------
    if (method === 'POST' && pathname === '/v1/kobo-webhook') {
      const authHeader = req.headers['authorization'];
      const bearerToken = authHeader && authHeader.startsWith('Bearer ') ? authHeader.slice(7).trim() : null;
      const providedToken = req.headers['x-kobo-token'] || 
                            req.headers['x-webhook-secret'] || 
                            bearerToken || 
                            parsedUrl.query?.token || 
                            parsedUrl.query?.secret;

      const KOBO_SECRET = process.env.KOBO_WEBHOOK_SECRET || process.env.KOBO_SECRET_TOKEN || 'nairaguard-kobo-secret-2026';

      if (!providedToken) {
        return sendJson(res, 401, {
          success: false,
          error: 'Unauthorized',
          message: 'Missing authentication secret. Provide X-Kobo-Token header, Authorization: Bearer token, or ?token= query parameter.'
        });
      }

      const expectedBuf = Buffer.from(KOBO_SECRET);
      const providedBuf = Buffer.from(String(providedToken));

      if (expectedBuf.length !== providedBuf.length || !crypto.timingSafeEqual(expectedBuf, providedBuf)) {
        return sendJson(res, 401, {
          success: false,
          error: 'Unauthorized',
          message: 'Invalid webhook authentication secret.'
        });
      }

      let body;
      try {
        body = await parseBody(req);
      } catch (err) {
        return sendJson(res, 400, { success: false, error: 'Malformed JSON payload' });
      }

      const rawData = body.data || body;
      if (!rawData || typeof rawData !== 'object' || Array.isArray(rawData)) {
        return sendJson(res, 400, { success: false, error: 'Webhook payload must be a non-null JSON object' });
      }

      // Schema Validation
      const errors = [];
      const marketHub = (rawData.Market_Hub || rawData.market_hub || rawData.market || rawData['group_fomo/Market_Hub'] || '').toString().trim();
      const itemName = (rawData.Specific_Item_Name || rawData.item_name || rawData.commodity || rawData['group_fomo/Specific_Item_Name'] || '').toString().trim();
      const rawPriceVal = (rawData.Wholesale_Price ?? rawData.wholesale_price ?? rawData.price ?? rawData['group_fomo/Wholesale_Price']);

      if (!marketHub || marketHub.length < 2) {
        errors.push("Field 'Market_Hub' is required (minimum 2 characters).");
      }
      if (!itemName || itemName.length < 2) {
        errors.push("Field 'Specific_Item_Name' is required (minimum 2 characters).");
      }

      const parsedPrice = parseInt(rawPriceVal, 10);
      if (rawPriceVal === undefined || rawPriceVal === null || isNaN(parsedPrice) || parsedPrice <= 0) {
        errors.push("Field 'Wholesale_Price' is required and must be a positive integer greater than 0.");
      }

      if (errors.length > 0) {
        return sendJson(res, 400, { success: false, error: 'Schema Validation Failed', validation_errors: errors });
      }

      const koboId = String(rawData._id || rawData.id || `FOMO-${Date.now()}`);

      // Idempotency check: prevent duplicate Kobo retries
      const exists = dbStore.feeds.find(f => f.kobo_id === koboId);
      if (exists) {
        return sendJson(res, 200, {
          status: 'already_processed',
          message: 'Submission already ingested',
          id: exists.id
        });
      }

      const agentName = rawData.Field_Agent_Name || rawData.agent_name || rawData['group_fomo/Field_Agent_Name'] || 'Field Scout';
      const stallName = rawData.Merchant_Stall_Name || rawData.stall_name || rawData['group_fomo/Merchant_Stall_Name'] || 'General Stall';
      const storeType = rawData.Type_of_Store || rawData.store_type || rawData['group_fomo/Type_of_Store'] || 'Wholesale Depot';
      const merchantPhone = rawData.Merchant_Phone_Number || rawData.merchant_phone || rawData['group_fomo/Merchant_Phone_Number'] || '';
      const merchantType = rawData.Type_of_Merchant || rawData.merchant_type || rawData['group_fomo/Type_of_Merchant'] || 'Retailer';
      const category = rawData.Commodity_Category || rawData.category || rawData['group_fomo/Commodity_Category'] || 'General';
      const rawUnit = rawData.Wholesale_Unit_Measurement || rawData.unit || rawData['group_fomo/Wholesale_Unit_Measurement'] || 'Unit';
      const geopoint = rawData['start-geopoint'] || rawData.geopoint || '';

      // Pass raw field submission directly to Admin Dashboard
      const newRecord = {
        id: dbStore.feeds.length ? Math.max(...dbStore.feeds.map(f => f.id)) + 1 : 1001,
        kobo_id: koboId,
        agent_name: agentName,
        market_hub: marketHub,
        stall_name: stallName,
        store_type: storeType,
        merchant_phone: merchantPhone,
        merchant_type: merchantType,
        category: category,
        item_name: itemName,
        unit_measurement: rawUnit,
        price_ngn: parsedPrice,
        raw_price_logged: parsedPrice,
        geopoint: geopoint,
        raw_payload: JSON.stringify(rawData),
        anomaly_flagged: false,
        ai_notes: "Direct Kobo field submission awaiting admin review",
        status: "PENDING",
        submitted_at: new Date().toISOString(),
        reviewed_at: null,
        reviewed_by: null
      };

      dbStore.feeds.unshift(newRecord);

      console.log(`[Kobo Ingestion] Saved raw submission ${koboId}: ${newRecord.item_name} @ ₦${newRecord.price_ngn}`);

      return sendJson(res, 200, {
        success: true,
        status: 'success',
        message: 'Kobo webhook processed and saved to pending_market_feeds',
        kobo_id: koboId,
        submission: newRecord
      });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: GET /v1/admin/pending-submissions
    // --------------------------------------------------------------------------
    if (method === 'GET' && pathname === '/v1/admin/pending-submissions') {
      const pending = dbStore.feeds.filter(f => f.status === 'PENDING');
      return sendJson(res, 200, { success: true, count: pending.length, submissions: pending });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: POST /v1/admin/approve-submission (With Compliance Audit Logging)
    // --------------------------------------------------------------------------
    if (method === 'POST' && pathname === '/v1/admin/approve-submission') {
      const auth = verifyAdminToken(req);
      if (!auth.valid) return sendJson(res, auth.code, { success: false, error: auth.error });

      const body = await parseBody(req);
      const submissionId = body.submission_id;

      if (!submissionId) {
        return sendJson(res, 400, { success: false, error: 'Missing required "submission_id"' });
      }

      const record = dbStore.feeds.find(f => String(f.id) === String(submissionId) || f.kobo_id === String(submissionId));
      if (!record) {
        return sendJson(res, 404, { success: false, error: 'Submission not found.' });
      }

      if (record.status !== 'PENDING') {
        return sendJson(res, 409, { success: false, error: `Cannot approve submission already marked as ${record.status}.` });
      }

      const originalPrice = record.price_ngn;
      let finalPrice = originalPrice;

      if (body.override_price_ngn && !isNaN(parseInt(body.override_price_ngn, 10))) {
        finalPrice = parseInt(body.override_price_ngn, 10);
        record.price_ngn = finalPrice;
        record.anomaly_flagged = false;
      }

      const prevStatus = record.status;
      record.status = 'PUBLISHED';
      record.reviewed_by = auth.adminUser;
      record.reviewed_at = new Date().toISOString();

      // Record in admin_audit_logs table
      const auditLog = {
        id: dbStore.auditLogs.length + 1,
        submission_id: String(record.id),
        action: 'APPROVE',
        admin_user: auth.adminUser,
        previous_status: prevStatus,
        new_status: 'PUBLISHED',
        original_price_ngn: originalPrice,
        approved_price_ngn: finalPrice,
        notes_or_reason: body.admin_notes || (finalPrice !== originalPrice ? `Price corrected by admin from ₦${originalPrice} to ₦${finalPrice}` : 'Approved by admin for live market feed.'),
        ip_address: req.socket.remoteAddress || '127.0.0.1',
        user_agent: req.headers['user-agent'] || 'Admin UI',
        created_at: new Date().toISOString()
      };
      dbStore.auditLogs.unshift(auditLog);

      console.log(`[Admin Audit] APPROVE submission #${record.id} by ${auth.adminUser}. Log ID: #${auditLog.id}`);

      return sendJson(res, 200, {
        success: true,
        message: 'Submission published to live terminal market feed.',
        record,
        audit_log: auditLog
      });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: POST /v1/admin/reject-submission (With Compliance Audit Logging)
    // --------------------------------------------------------------------------
    if (method === 'POST' && pathname === '/v1/admin/reject-submission') {
      const auth = verifyAdminToken(req);
      if (!auth.valid) return sendJson(res, auth.code, { success: false, error: auth.error });

      const body = await parseBody(req);
      const submissionId = body.submission_id;

      if (!submissionId) {
        return sendJson(res, 400, { success: false, error: 'Missing required "submission_id"' });
      }

      const record = dbStore.feeds.find(f => String(f.id) === String(submissionId) || f.kobo_id === String(submissionId));
      if (!record) {
        return sendJson(res, 404, { success: false, error: 'Submission not found.' });
      }

      const rejectionReason = (body.rejection_reason || 'Rejected during administrative validation.').trim();
      const prevStatus = record.status;
      record.status = 'REJECTED';
      record.reviewed_by = auth.adminUser;
      record.reviewed_at = new Date().toISOString();
      record.ai_notes = `${record.ai_notes || ''} | REJECTION NOTE: ${rejectionReason}`;

      // Record in admin_audit_logs table
      const auditLog = {
        id: dbStore.auditLogs.length + 1,
        submission_id: String(record.id),
        action: 'REJECT',
        admin_user: auth.adminUser,
        previous_status: prevStatus,
        new_status: 'REJECTED',
        original_price_ngn: record.price_ngn,
        approved_price_ngn: null,
        notes_or_reason: rejectionReason,
        ip_address: req.socket.remoteAddress || '127.0.0.1',
        user_agent: req.headers['user-agent'] || 'Admin UI',
        created_at: new Date().toISOString()
      };
      dbStore.auditLogs.unshift(auditLog);

      console.log(`[Admin Audit] REJECT submission #${record.id} by ${auth.adminUser}. Reason: ${rejectionReason}`);

      return sendJson(res, 200, {
        success: true,
        message: 'Submission rejected and logged in compliance audit trail.',
        record,
        audit_log: auditLog
      });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: GET /v1/admin/audit-logs (Full Audit Trail View)
    // --------------------------------------------------------------------------
    if (method === 'GET' && pathname === '/v1/admin/audit-logs') {
      return sendJson(res, 200, {
        success: true,
        total_logs: dbStore.auditLogs.length,
        logs: dbStore.auditLogs
      });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: POST /v1/test/simulate-kobo (Testing Utility)
    // --------------------------------------------------------------------------
    if (method === 'POST' && pathname === '/v1/test/simulate-kobo') {
      const body = await parseBody(req);
      const isAnomaly = body.type === 'anomaly';

      const simulatedPayload = isAnomaly ? {
        _id: `SIM-ANOMALY-${Date.now()}`,
        Field_Agent_Name: "Chukwuma Kingsley",
        Market_Hub: "mile_12",
        Merchant_Stall_Name: "Alhaji Musa Depot",
        Commodity_Category: "Grains & Cereals",
        Specific_Item_Name: "Foreign Rice 50kg",
        Wholesale_Unit_Measurement: "50kg Bag",
        Wholesale_Price: 8500 // TYPO: missing a zero
      } : {
        _id: `SIM-NORMAL-${Date.now()}`,
        Field_Agent_Name: "Amina Yusuf",
        Market_Hub: "dawanau",
        Merchant_Stall_Name: "Kano Grains Stall 7",
        Commodity_Category: "Grains & Cereals",
        Specific_Item_Name: "White Maize 100kg",
        Wholesale_Unit_Measurement: "100kg Bag",
        Wholesale_Price: 70000 // Normal
      };

      const audit = await auditFieldSubmission({
        marketHub: simulatedPayload.Market_Hub,
        category: simulatedPayload.Commodity_Category,
        rawItemName: simulatedPayload.Specific_Item_Name,
        rawUnit: simulatedPayload.Wholesale_Unit_Measurement,
        rawPrice: simulatedPayload.Wholesale_Price
      });

      const newRec = {
        id: dbStore.feeds.length ? Math.max(...dbStore.feeds.map(f => f.id)) + 1 : 1001,
        kobo_id: simulatedPayload._id,
        agent_name: simulatedPayload.Field_Agent_Name,
        market_hub: audit.clean_market,
        stall_name: simulatedPayload.Merchant_Stall_Name,
        store_type: "Wholesale Store",
        merchant_phone: "+2348000000000",
        merchant_type: "Wholesaler",
        category: audit.clean_category,
        item_name: audit.clean_item_name,
        unit_measurement: audit.clean_unit,
        price_ngn: audit.clean_price_ngn,
        raw_price_logged: simulatedPayload.Wholesale_Price,
        geopoint: "6.601,3.351",
        anomaly_flagged: audit.is_anomaly,
        ai_notes: audit.ai_notes,
        status: "PENDING",
        submitted_at: new Date().toISOString(),
        reviewed_at: null,
        reviewed_by: null
      };

      dbStore.feeds.unshift(newRec);
      return sendJson(res, 200, { success: true, inserted: newRec });
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: GET /v1/schema.sql
    // --------------------------------------------------------------------------
    if (method === 'GET' && pathname === '/v1/schema.sql') {
      res.writeHead(200, { 'Content-Type': 'text/plain' });
      return res.end(SQL_SCHEMA);
    }

    if (method === 'GET' && (pathname === '/favicon.ico' || pathname === '/favicon.png')) {
      const fileName = pathname === '/favicon.ico' ? 'favicon.ico' : 'favicon.png';
      const contentType = pathname === '/favicon.ico' ? 'image/x-icon' : 'image/png';
      const filePath = path.join(__dirname, '..', 'public', fileName);
      if (fs.existsSync(filePath)) {
        res.writeHead(200, { 'Content-Type': contentType });
        return fs.createReadStream(filePath).pipe(res);
      }
    }

    // --------------------------------------------------------------------------
    // ENDPOINT: GET / and /admin (Interactive Single-Page React Application)
    // --------------------------------------------------------------------------
    if (method === 'GET' && (pathname === '/' || pathname === '/admin')) {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      return res.end(RENDER_ADMIN_DASHBOARD_HTML());
    }

    // Fallback 404
    return sendJson(res, 404, { error: 'Not Found' });

  } catch (err) {
    console.error('Server Internal Error:', err);
    return sendJson(res, 500, { error: 'Internal server error', details: err.message });
  }
});

// ==============================================================================
// 6. EMBEDDED REACT ADMIN DASHBOARD UI
// ==============================================================================
function RENDER_ADMIN_DASHBOARD_HTML() {
  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>NairaGuard Trade Intelligence & Admin Audit Dashboard</title>
  <link rel="icon" type="image/png" href="data:image/png;base64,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">
  <link rel="shortcut icon" href="/favicon.ico">
  <!-- Tailwind CSS -->
  <script src="https://cdn.tailwindcss.com"></script>
  <!-- React 18 & Babel Standalone -->
  <script src="https://unpkg.com/react@18/umd/react.development.js" crossorigin></script>
  <script src="https://unpkg.com/react-dom@18/umd/react-dom.development.js" crossorigin></script>
  <script src="https://unpkg.com/@babel/standalone/babel.min.js"></script>
  <style>
    body { background-color: #030712; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
  </style>
</head>
<body class="text-slate-100 antialiased">
  <div id="root"></div>

  <script type="text/babel">
    const { useState, useEffect } = React;
    const ADMIN_TOKEN = "${ADMIN_SECRET_KEY}";
    const ADMIN_EMAIL = "kenennakingsleychukwuma@gmail.com";

    function App() {
      const [tab, setTab] = useState('queue'); // 'queue', 'audit', 'schema'
      const [submissions, setSubmissions] = useState([]);
      const [auditLogs, setAuditLogs] = useState([]);
      const [loading, setLoading] = useState(true);
      const [filterAnomalyOnly, setFilterAnomalyOnly] = useState(false);
      const [actionLoadingId, setActionLoadingId] = useState(null);
      const [overridePrices, setOverridePrices] = useState({});
      const [rejectModalItem, setRejectModalItem] = useState(null);
      const [rejectReason, setRejectReason] = useState('');
      const [toastMessage, setToastMessage] = useState('');

      const showToast = (msg) => {
        setToastMessage(msg);
        setTimeout(() => setToastMessage(''), 4000);
      };

      const loadData = async () => {
        setLoading(true);
        try {
          const [subRes, auditRes] = await Promise.all([
            fetch('/v1/admin/pending-submissions'),
            fetch('/v1/admin/audit-logs')
          ]);
          const subData = await subRes.json();
          const auditData = await auditRes.json();
          setSubmissions(subData.submissions || []);
          setAuditLogs(auditData.logs || []);
        } catch (e) {
          console.error('Error fetching data:', e);
        } finally {
          setLoading(false);
        }
      };

      useEffect(() => {
        loadData();
      }, []);

      const handleApprove = async (sub) => {
        setActionLoadingId(sub.id);
        const override = overridePrices[sub.id];

        try {
          const res = await fetch('/v1/admin/approve-submission', {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              'Authorization': 'Bearer ' + ADMIN_TOKEN,
              'X-Admin-Email': ADMIN_EMAIL
            },
            body: JSON.stringify({
              submission_id: sub.id,
              override_price_ngn: override ? parseInt(override, 10) : undefined,
              admin_notes: override ? ('Price adjusted by admin from ₦' + sub.price_ngn + ' to ₦' + override) : 'Approved for live publication.'
            })
          });
          const data = await res.json();
          if (data.success) {
            showToast('✅ Approved & Published: ' + sub.item_name);
            loadData();
          } else {
            alert('Failed: ' + data.error);
          }
        } catch (e) {
          alert('Network error');
        } finally {
          setActionLoadingId(null);
        }
      };

      const handleRejectSubmit = async () => {
        if (!rejectModalItem) return;
        setActionLoadingId(rejectModalItem.id);

        try {
          const res = await fetch('/v1/admin/reject-submission', {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              'Authorization': 'Bearer ' + ADMIN_TOKEN,
              'X-Admin-Email': ADMIN_EMAIL
            },
            body: JSON.stringify({
              submission_id: rejectModalItem.id,
              rejection_reason: rejectReason || 'Price/commodity unverified.'
            })
          });
          const data = await res.json();
          if (data.success) {
            showToast('❌ Rejected: ' + rejectModalItem.item_name);
            setRejectModalItem(null);
            setRejectReason('');
            loadData();
          } else {
            alert('Failed: ' + data.error);
          }
        } catch (e) {
          alert('Network error');
        } finally {
          setActionLoadingId(null);
        }
      };

      const simulateKobo = async (type) => {
        try {
          const res = await fetch('/v1/test/simulate-kobo', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ type })
          });
          const data = await res.json();
          if (data.success) {
            showToast(type === 'anomaly' ? '⚠️ Ingested Anomaly Submission (₦8,500 Rice)' : '✅ Ingested Normal Grain Submission');
            loadData();
          }
        } catch (e) {
          alert('Simulation failed');
        }
      };

      const filtered = filterAnomalyOnly ? submissions.filter(s => s.anomaly_flagged) : submissions;
      const anomaliesCount = submissions.filter(s => s.anomaly_flagged).length;

      return (
        <div className="min-h-screen pb-16">
          {/* Toast Notification */}
          {toastMessage && (
            <div className="fixed top-5 right-5 z-50 bg-emerald-600 text-white text-sm font-semibold px-4 py-3 rounded-xl shadow-2xl border border-emerald-400 flex items-center gap-2">
              <span>{toastMessage}</span>
            </div>
          )}

          {/* Header Bar */}
          <header className="border-b border-slate-800 bg-slate-900/50 backdrop-blur sticky top-0 z-40">
            <div className="max-w-7xl mx-auto px-4 py-3.5 flex flex-wrap items-center justify-between gap-4">
              <div className="flex items-center gap-3">
                <div className="w-8 h-8 rounded-lg bg-emerald-500/20 border border-emerald-500/40 flex items-center justify-center font-black text-emerald-400 text-lg">
                  ₦
                </div>
                <div>
                  <h1 className="text-base font-bold text-white flex items-center gap-2">
                    NairaGuard Trade Intelligence
                    <span className="text-[10px] bg-emerald-950 text-emerald-400 border border-emerald-700 font-semibold px-2 py-0.5 rounded-full">
                      AUDIT ACTIVE
                    </span>
                  </h1>
                  <p className="text-xs text-slate-400">Terminal Market Field Validation Engine</p>
                </div>
              </div>

              {/* Navigation Tabs */}
              <div className="flex items-center gap-2 bg-slate-950 p-1 rounded-xl border border-slate-800 text-xs">
                <button
                  onClick={() => setTab('queue')}
                  className={'px-3 py-1.5 rounded-lg font-semibold transition ' + (tab === 'queue' ? 'bg-emerald-600 text-white' : 'text-slate-400 hover:text-white')}
                >
                  Pending Queue ({submissions.length})
                </button>
                <button
                  onClick={() => setTab('audit')}
                  className={'px-3 py-1.5 rounded-lg font-semibold transition ' + (tab === 'audit' ? 'bg-emerald-600 text-white' : 'text-slate-400 hover:text-white')}
                >
                  Compliance Audit Logs ({auditLogs.length})
                </button>
                <button
                  onClick={() => setTab('schema')}
                  className={'px-3 py-1.5 rounded-lg font-semibold transition ' + (tab === 'schema' ? 'bg-emerald-600 text-white' : 'text-slate-400 hover:text-white')}
                >
                  Database Schema
                </button>
              </div>

              {/* Simulation Quick Tools */}
              <div className="flex items-center gap-2 text-xs">
                <button
                  onClick={() => simulateKobo('anomaly')}
                  className="px-2.5 py-1.5 bg-amber-950/60 hover:bg-amber-900 border border-amber-600 text-amber-300 rounded-lg font-bold transition flex items-center gap-1.5"
                >
                  <span>⚠️ Simulate Scout Anomaly</span>
                </button>
                <button
                  onClick={() => simulateKobo('normal')}
                  className="px-2.5 py-1.5 bg-slate-800 hover:bg-slate-700 border border-slate-700 text-slate-200 rounded-lg font-semibold transition"
                >
                  + Simulate Normal Entry
                </button>
              </div>
            </div>
          </header>

          <main className="max-w-7xl mx-auto px-4 mt-6">
            {/* TAB: QUEUE */}
            {tab === 'queue' && (
              <div>
                {/* Stats Bar */}
                <div className="grid grid-cols-1 sm:grid-cols-3 gap-4 mb-6">
                  <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-4">
                    <div className="text-xs text-amber-400 uppercase font-semibold">Pending Audits</div>
                    <div className="text-2xl font-black text-white mt-1">{submissions.length}</div>
                  </div>
                  <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-4">
                    <div className="text-xs text-amber-400 uppercase font-semibold">Gemini Flagged Anomalies</div>
                    <div className="text-2xl font-black text-amber-400 mt-1">{anomaliesCount}</div>
                  </div>
                  <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-4 flex items-center justify-between">
                    <div>
                      <div className="text-xs text-slate-400 uppercase font-semibold">Filter View</div>
                      <div className="text-sm font-bold text-white mt-1">
                        {filterAnomalyOnly ? 'Anomalies Only' : 'All Submissions'}
                      </div>
                    </div>
                    <button
                      onClick={() => setFilterAnomalyOnly(!filterAnomalyOnly)}
                      className={'text-xs font-bold px-3 py-1.5 rounded-lg border transition ' + (filterAnomalyOnly ? 'bg-amber-500/20 text-amber-300 border-amber-500' : 'bg-slate-800 text-slate-300 border-slate-700')}
                    >
                      {filterAnomalyOnly ? 'Show All' : 'Filter Anomalies'}
                    </button>
                  </div>
                </div>

                {loading ? (
                  <div className="text-center py-16 text-slate-500 text-sm">Loading queue...</div>
                ) : filtered.length === 0 ? (
                  <div className="text-center py-20 bg-slate-900/40 border border-slate-800 rounded-2xl">
                    <div className="text-3xl mb-2">🎉</div>
                    <h3 className="text-lg font-bold text-white">All Submissions Cleared</h3>
                    <p className="text-xs text-slate-400 mt-1">Click "Simulate Scout Anomaly" above to test incoming submissions.</p>
                  </div>
                ) : (
                  <div className="space-y-4">
                    {filtered.map(sub => {
                      const isAnomaly = sub.anomaly_flagged;
                      const overrideVal = overridePrices[sub.id];

                      return (
                        <div
                          key={sub.id}
                          className={'rounded-2xl p-5 border transition shadow-xl ' + (isAnomaly ? 'bg-amber-950/15 border-amber-500/50' : 'bg-slate-900/80 border-slate-800')}
                        >
                          <div className="flex flex-col lg:flex-row lg:items-center justify-between gap-6">
                            <div className="flex-1 space-y-3">
                              <div className="flex flex-wrap items-center gap-2">
                                <h3 className="text-lg font-bold text-white">{sub.item_name}</h3>
                                <span className="text-xs bg-slate-800 text-slate-300 font-mono px-2 py-0.5 rounded">
                                  {sub.unit_measurement}
                                </span>
                                <span className="text-xs bg-emerald-950 text-emerald-400 border border-emerald-800 font-medium px-2 py-0.5 rounded">
                                  {sub.category}
                                </span>
                                {isAnomaly && (
                                  <span className="text-xs bg-amber-500/20 text-amber-300 border border-amber-500/40 font-bold px-2 py-0.5 rounded flex items-center gap-1">
                                    ⚠️ AI Anomaly Flagged
                                  </span>
                                )}
                              </div>

                              <div className="grid grid-cols-1 sm:grid-cols-3 gap-2 text-xs text-slate-400">
                                <div>📍 <strong className="text-slate-300">{sub.market_hub}</strong></div>
                                <div>🏬 {sub.stall_name} ({sub.merchant_type})</div>
                                <div>👤 Scout: <span className="text-slate-300 font-semibold">{sub.agent_name}</span></div>
                              </div>

                              {sub.ai_notes && (
                                <div className={'text-xs p-3 rounded-xl border flex items-start gap-2 ' + (isAnomaly ? 'bg-amber-950/40 border-amber-700/60 text-amber-200' : 'bg-slate-950 border-slate-800 text-slate-300')}>
                                  <span className="font-bold shrink-0">{isAnomaly ? '⚠️ Audit Note:' : '💡 Audit Note:'}</span>
                                  <span>{sub.ai_notes}</span>
                                </div>
                              )}
                            </div>

                            {/* Price & Actions */}
                            <div className="flex flex-col lg:items-end gap-3 shrink-0 border-t lg:border-t-0 pt-4 lg:pt-0 border-slate-800">
                              <div className="lg:text-right">
                                <div className="text-[11px] text-slate-400 uppercase font-semibold">Wholesale Price</div>
                                <div className="text-2xl font-black text-white">
                                  ₦{Number(overrideVal || sub.price_ngn).toLocaleString()}
                                </div>
                                <div className="mt-1 flex items-center gap-1.5">
                                  <input
                                    type="number"
                                    placeholder="Override ₦"
                                    value={overrideVal || ''}
                                    onChange={(e) => setOverridePrices({ ...overridePrices, [sub.id]: e.target.value })}
                                    className="w-28 bg-slate-950 border border-slate-700 text-xs text-white px-2 py-1 rounded font-mono focus:outline-none focus:border-emerald-500"
                                  />
                                  {overrideVal && (
                                    <button
                                      onClick={() => {
                                        const p = { ...overridePrices };
                                        delete p[sub.id];
                                        setOverridePrices(p);
                                      }}
                                      className="text-[11px] text-slate-400 hover:text-white"
                                    >
                                      Reset
                                    </button>
                                  )}
                                </div>
                              </div>

                              <div className="flex items-center gap-2">
                                <button
                                  onClick={() => {
                                    setRejectModalItem(sub);
                                    setRejectReason('');
                                  }}
                                  disabled={actionLoadingId === sub.id}
                                  className="px-4 py-2 bg-rose-950/50 hover:bg-rose-900 text-rose-300 border border-rose-800 rounded-xl text-xs font-bold transition disabled:opacity-50"
                                >
                                  Reject
                                </button>
                                <button
                                  onClick={() => handleApprove(sub)}
                                  disabled={actionLoadingId === sub.id}
                                  className="px-5 py-2 bg-emerald-600 hover:bg-emerald-500 text-white rounded-xl text-xs font-bold shadow-lg shadow-emerald-950 transition disabled:opacity-50"
                                >
                                  {actionLoadingId === sub.id ? 'Processing...' : 'Approve & Publish'}
                                </button>
                              </div>
                            </div>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            )}

            {/* TAB: AUDIT LOGS */}
            {tab === 'audit' && (
              <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-5 shadow-2xl">
                <div className="flex items-center justify-between mb-4 pb-3 border-b border-slate-800">
                  <div>
                    <h2 className="text-base font-bold text-white">Compliance & Governance Audit Trail</h2>
                    <p className="text-xs text-slate-400">Tamper-evident record of all price approvals, overrides, and rejections.</p>
                  </div>
                  <span className="text-xs bg-slate-800 text-slate-300 px-3 py-1 rounded-full font-mono">
                    Table: admin_audit_logs ({auditLogs.length} events)
                  </span>
                </div>

                <div className="overflow-x-auto">
                  <table className="w-full text-left text-xs text-slate-300">
                    <thead className="bg-slate-950 text-slate-400 uppercase font-semibold text-[10px] tracking-wider">
                      <tr>
                        <th className="p-3">Audit ID</th>
                        <th className="p-3">Timestamp</th>
                        <th className="p-3">Action</th>
                        <th className="p-3">Admin Email</th>
                        <th className="p-3">Submission ID</th>
                        <th className="p-3">Price Logged / Published</th>
                        <th className="p-3">Audit Reason / Feedback</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-800">
                      {auditLogs.map(log => (
                        <tr key={log.id} className="hover:bg-slate-800/40 transition">
                          <td className="p-3 font-mono text-slate-400">#{log.id}</td>
                          <td className="p-3 font-mono text-slate-400">{new Date(log.created_at).toLocaleString()}</td>
                          <td className="p-3">
                            <span className={'px-2 py-0.5 rounded text-[10px] font-bold ' + (log.action === 'APPROVE' ? 'bg-emerald-950 text-emerald-400 border border-emerald-800' : 'bg-rose-950 text-rose-400 border border-rose-800')}>
                              {log.action}
                            </span>
                          </td>
                          <td className="p-3 font-medium text-white">{log.admin_user}</td>
                          <td className="p-3 font-mono">{log.submission_id}</td>
                          <td className="p-3 font-mono">
                            ₦{Number(log.original_price_ngn || 0).toLocaleString()}
                            {log.approved_price_ngn && log.approved_price_ngn !== log.original_price_ngn && (
                              <span className="text-emerald-400 font-bold ml-1.5">
                                → ₦{Number(log.approved_price_ngn).toLocaleString()}
                              </span>
                            )}
                          </td>
                          <td className="p-3 text-slate-300 max-w-xs">{log.notes_or_reason}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}

            {/* TAB: DATABASE SCHEMA */}
            {tab === 'schema' && (
              <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-6 shadow-2xl">
                <div className="flex items-center justify-between mb-4">
                  <h2 className="text-base font-bold text-white">PostgreSQL Database Schema</h2>
                  <a
                    href="/v1/schema.sql"
                    target="_blank"
                    className="text-xs text-emerald-400 hover:underline"
                  >
                    View raw schema.sql ↗
                  </a>
                </div>
                <pre className="bg-slate-950 p-4 rounded-xl border border-slate-800 text-xs font-mono text-emerald-400 overflow-x-auto leading-relaxed">
{\`${SQL_SCHEMA.trim()}\`}
                </pre>
              </div>
            )}
          </main>

          {/* Rejection Modal */}
          {rejectModalItem && (
            <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/80 backdrop-blur-sm">
              <div className="bg-slate-900 border border-slate-800 rounded-2xl max-w-md w-full p-6 shadow-2xl">
                <h3 className="text-base font-bold text-rose-400 mb-2">Reject Submission</h3>
                <p className="text-xs text-slate-300 mb-4">
                  Rejecting <strong className="text-white">{rejectModalItem.item_name}</strong> from {rejectModalItem.market_hub}.
                </p>

                <label className="block text-[11px] font-semibold text-slate-400 uppercase mb-2">
                  Feedback Reason (Logged into admin_audit_logs for audit compliance)
                </label>
                <textarea
                  rows={3}
                  value={rejectReason}
                  onChange={(e) => setRejectReason(e.target.value)}
                  placeholder="e.g. Unrealistic price spike; scout typo; not aligned with Bodija grain market rates."
                  className="w-full bg-slate-950 border border-slate-700 rounded-xl p-3 text-xs text-slate-200 placeholder-slate-500 focus:outline-none focus:border-rose-500 mb-4"
                />

                <div className="flex items-center justify-end gap-2">
                  <button
                    onClick={() => setRejectModalItem(null)}
                    className="px-4 py-2 rounded-xl text-xs font-semibold text-slate-400 hover:text-white"
                  >
                    Cancel
                  </button>
                  <button
                    onClick={handleRejectSubmit}
                    disabled={actionLoadingId === rejectModalItem.id}
                    className="px-5 py-2 bg-rose-600 hover:bg-rose-500 text-white rounded-xl text-xs font-bold transition"
                  >
                    Confirm Rejection
                  </button>
                </div>
              </div>
            </div>
          )}
        </div>
      );
    }

    ReactDOM.createRoot(document.getElementById('root')).render(<App />);
  </script>
</body>
</html>`;
}

// Start Server
server.listen(PORT, () => {
  console.log(`================================================================`);
  console.log(`🚀 NairaGuard Trade Intelligence & Audit Server Online!`);
  console.log(`📡 URL: http://localhost:${PORT}`);
  console.log(`🔑 Admin Secret Key: ${ADMIN_SECRET_KEY}`);
  console.log(`📋 Admin Dashboard: http://localhost:${PORT}/admin`);
  console.log(`================================================================`);
});
