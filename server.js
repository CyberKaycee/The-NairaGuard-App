import express from 'express';
import pg from 'pg';
import dotenv from 'dotenv';
import cors from 'cors';
import crypto from 'crypto';
import path from 'path';
import { fileURLToPath } from 'url';

dotenv.config();

const { Pool } = pg;

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const app = express();
app.use(cors());
app.use(express.json({ limit: '10mb' }));
app.use(express.static(path.join(__dirname, 'public')));

app.get('/favicon.ico', (req, res) => {
  res.sendFile(path.join(__dirname, 'public', 'favicon.ico'));
});

app.get('/favicon.png', (req, res) => {
  res.sendFile(path.join(__dirname, 'public', 'favicon.png'));
});

// Shared secrets
const KOBO_WEBHOOK_SECRET = process.env.KOBO_WEBHOOK_SECRET || process.env.KOBO_SECRET_TOKEN || 'nairaguard-kobo-secret-2026';
const ADMIN_SECRET_KEY = process.env.ADMIN_SECRET_KEY || 'nairaguard-admin-secret-2026';

// In-memory fallback store to ensure seamless real-time synchronization
// across environments even if Supabase PostgreSQL is unreachable or unconfigured
const inMemoryFeeds = [];
const inMemoryAuditLogs = [];
const inMemoryMarketPrices = [];

// Initialize Supabase PostgreSQL Connection Pool
let pool = null;
if (process.env.DATABASE_URL || process.env.SUPABASE_DB_URL) {
  try {
    pool = new Pool({
      connectionString: process.env.DATABASE_URL || process.env.SUPABASE_DB_URL,
      ssl: process.env.NODE_ENV === 'production' || process.env.DATABASE_URL?.includes('supabase.co')
        ? { rejectUnauthorized: false }
        : false
    });
    initDb();
  } catch (err) {
    console.warn('⚠️ PostgreSQL pool initialization warning:', err.message);
  }
}

/**
 * Bootstrap required database schema in PostgreSQL if connected
 */
async function initDb() {
  if (!pool) return;
  try {
    await pool.query(`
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
        raw_payload TEXT,
        anomaly_flagged BOOLEAN DEFAULT FALSE,
        ai_notes TEXT,
        status VARCHAR(30) DEFAULT 'PENDING',
        submitted_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
        reviewed_at TIMESTAMPTZ,
        reviewed_by VARCHAR(100)
      );

      CREATE INDEX IF NOT EXISTS idx_feeds_status ON pending_market_feeds(status);
      CREATE INDEX IF NOT EXISTS idx_feeds_market ON pending_market_feeds(market_hub);
      CREATE INDEX IF NOT EXISTS idx_feeds_kobo_id ON pending_market_feeds(kobo_id);

      CREATE TABLE IF NOT EXISTS admin_audit_logs (
        id BIGSERIAL PRIMARY KEY,
        submission_id VARCHAR(100) NOT NULL,
        action VARCHAR(32) NOT NULL,
        admin_user VARCHAR(120) NOT NULL,
        previous_status VARCHAR(32) NOT NULL,
        new_status VARCHAR(32) NOT NULL,
        original_price_ngn INTEGER,
        approved_price_ngn INTEGER,
        notes_or_reason TEXT,
        ip_address VARCHAR(64),
        user_agent TEXT,
        created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
      );

      CREATE INDEX IF NOT EXISTS idx_audit_submission_id ON admin_audit_logs(submission_id);
      CREATE INDEX IF NOT EXISTS idx_audit_created_at ON admin_audit_logs(created_at DESC);

      CREATE TABLE IF NOT EXISTS published_market_prices (
        id BIGSERIAL PRIMARY KEY,
        commodity_name VARCHAR(150) NOT NULL,
        category VARCHAR(100) NOT NULL DEFAULT 'Grains',
        market_location VARCHAR(150) NOT NULL,
        wholesale_unit VARCHAR(100) DEFAULT 'Unit',
        micro_unit VARCHAR(100) DEFAULT 'Single Unit',
        conversion_factor DOUBLE PRECISION NOT NULL DEFAULT 1.0,
        wholesale_price DOUBLE PRECISION NOT NULL,
        retail_price DOUBLE PRECISION NOT NULL,
        updated_by VARCHAR(120) DEFAULT 'Admin',
        updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
        UNIQUE(commodity_name, market_location)
      );

      CREATE INDEX IF NOT EXISTS idx_published_prices_updated_at ON published_market_prices(updated_at DESC);
    `);
    console.log('✅ PostgreSQL database tables verified (pending_market_feeds, admin_audit_logs & published_market_prices)');
  } catch (err) {
    console.warn('⚠️ Table bootstrap warning:', err.message);
  }
}

/**
 * Timing-safe authentication validation for incoming KoboToolbox webhooks
 */
function verifyKoboWebhookAuth(req) {
  const authHeader = req.headers['authorization'];
  const bearerToken = authHeader && authHeader.startsWith('Bearer ') ? authHeader.slice(7).trim() : null;
  const providedToken = req.headers['x-kobo-token'] || 
                        req.headers['x-webhook-secret'] || 
                        bearerToken || 
                        req.query?.token || 
                        req.query?.secret;

  if (!providedToken) {
    return {
      authorized: false,
      reason: 'Missing authentication token. Provide X-Kobo-Token header, Authorization: Bearer token, or ?token= query parameter.'
    };
  }

  const expectedBuf = Buffer.from(KOBO_WEBHOOK_SECRET);
  const providedBuf = Buffer.from(String(providedToken));

  if (expectedBuf.length !== providedBuf.length || !crypto.timingSafeEqual(expectedBuf, providedBuf)) {
    return {
      authorized: false,
      reason: 'Invalid webhook authentication token.'
    };
  }

  return { authorized: true };
}

/**
 * Strict schema validation for incoming KoboToolbox JSON payloads
 */
function validateKoboPayload(rawData) {
  const errors = [];
  if (!rawData || typeof rawData !== 'object' || Array.isArray(rawData)) {
    return { isValid: false, errors: ['Webhook payload must be a non-null JSON object'] };
  }

  const koboId = String(
    rawData._id ||
    rawData.id ||
    rawData._uuid ||
    rawData.uuid ||
    `FOMO-${Date.now()}-${Math.floor(Math.random() * 10000)}`
  );

  const marketHub = (
    rawData.Market_Hub ||
    rawData.market_hub ||
    rawData.market ||
    rawData['group_fomo/Market_Hub'] ||
    rawData['group_market/Market_Hub'] ||
    ''
  ).toString().trim();

  const itemName = (
    rawData.Specific_Item_Name ||
    rawData.item_name ||
    rawData.commodity ||
    rawData.commodity_name ||
    rawData['group_fomo/Specific_Item_Name'] ||
    rawData['group_market/Specific_Item_Name'] ||
    ''
  ).toString().trim();

  const rawPriceVal = (
    rawData.Wholesale_Price ??
    rawData.wholesale_price ??
    rawData.price ??
    rawData['group_fomo/Wholesale_Price'] ??
    rawData['group_pricing/Wholesale_Price']
  );

  const unit = (
    rawData.Wholesale_Unit_Measurement ||
    rawData.wholesale_unit ||
    rawData.unit_measurement ||
    rawData.unit ||
    rawData['group_fomo/Wholesale_Unit_Measurement'] ||
    'Standard Wholesale Unit'
  ).toString().trim();

  const category = (
    rawData.Commodity_Category ||
    rawData.category ||
    rawData['group_fomo/Commodity_Category'] ||
    'Grains & Commodities'
  ).toString().trim();

  const agentName = (
    rawData.Field_Agent_Name ||
    rawData.agent_name ||
    rawData._submitted_by ||
    rawData['group_fomo/Field_Agent_Name'] ||
    'Field Scout'
  ).toString().trim();

  const stallName = (
    rawData.Merchant_Stall_Name ||
    rawData.stall_name ||
    rawData['group_fomo/Merchant_Stall_Name'] ||
    'General Terminal Stall'
  ).toString().trim();

  const merchantType = (
    rawData.Type_of_Merchant ||
    rawData.merchant_type ||
    rawData['group_fomo/Type_of_Merchant'] ||
    'Wholesaler'
  ).toString().trim();

  const storeType = (
    rawData.Type_of_Store ||
    rawData.store_type ||
    rawData['group_fomo/Type_of_Store'] ||
    'Lock-up Stall'
  ).toString().trim();

  const geopoint = (
    rawData['start-geopoint'] ||
    rawData.geopoint ||
    (Array.isArray(rawData._geolocation) ? rawData._geolocation.join(',') : '') ||
    ''
  ).toString().trim();

  const submittedAt = rawData._submission_time || rawData.submitted_at || new Date().toISOString();

  // Validate required fields
  if (!marketHub || marketHub.length < 2) {
    errors.push("Field 'Market_Hub' is required (minimum 2 characters).");
  } else if (marketHub.length > 200) {
    errors.push("Field 'Market_Hub' cannot exceed 200 characters.");
  }

  if (!itemName || itemName.length < 2) {
    errors.push("Field 'Specific_Item_Name' is required (minimum 2 characters).");
  } else if (itemName.length > 200) {
    errors.push("Field 'Specific_Item_Name' cannot exceed 200 characters.");
  }

  const parsedPrice = parseInt(rawPriceVal, 10);
  if (rawPriceVal === undefined || rawPriceVal === null || isNaN(parsedPrice) || parsedPrice <= 0) {
    errors.push("Field 'Wholesale_Price' is required and must be a positive integer greater than 0.");
  } else if (parsedPrice > 500000000) {
    errors.push("Field 'Wholesale_Price' cannot exceed 500,000,000 NGN.");
  }

  return {
    isValid: errors.length === 0,
    errors,
    record: {
      kobo_id: koboId,
      agent_name: agentName,
      market_hub: marketHub,
      stall_name: stallName,
      merchant_type: merchantType,
      store_type: storeType,
      category,
      item_name: itemName,
      unit_measurement: unit,
      price_ngn: parsedPrice,
      raw_price_logged: parsedPrice,
      geopoint,
      raw_payload: JSON.stringify(rawData),
      anomaly_flagged: false,
      ai_notes: 'Direct Kobo field submission awaiting admin review',
      status: 'PENDING',
      submitted_at: submittedAt,
      reviewed_at: null,
      reviewed_by: null
    }
  };
}

/**
 * LIVE SECURE KOBO WEBHOOK INGESTION ENDPOINT
 * Directly consumes raw KoboToolbox JSON webhooks, validates schema, and saves to pending_market_feeds.
 */
app.post('/v1/kobo-webhook', async (req, res) => {
  try {
    // 1. Authenticate Request
    const authResult = verifyKoboWebhookAuth(req);
    if (!authResult.authorized) {
      console.warn('⛔ Unauthorized Kobo webhook attempt:', authResult.reason);
      return res.status(401).json({
        success: false,
        error: 'Unauthorized',
        message: authResult.reason
      });
    }

    // 2. Extract Data (KoboToolbox can send data flat or nested under req.body.data)
    const rawData = req.body.data || req.body;
    console.log('📥 Incoming Kobo Webhook Payload:', JSON.stringify(rawData, null, 2));

    // 3. Schema Validation
    const validation = validateKoboPayload(rawData);
    if (!validation.isValid) {
      console.warn('⚠️ Kobo Webhook Schema Validation Failed:', validation.errors);
      return res.status(400).json({
        success: false,
        error: 'Schema Validation Failed',
        validation_errors: validation.errors
      });
    }

    const record = validation.record;
    record.id = inMemoryFeeds.length ? Math.max(...inMemoryFeeds.map(f => f.id || 0)) + 1 : 1001;

    // 4. Save to in-memory store for instant synchronization
    const existingIndex = inMemoryFeeds.findIndex(f => f.kobo_id === record.kobo_id);
    if (existingIndex >= 0) {
      inMemoryFeeds[existingIndex] = { ...inMemoryFeeds[existingIndex], ...record };
    } else {
      inMemoryFeeds.unshift(record);
    }

    // 5. Persist Raw Data to PostgreSQL 'pending_market_feeds' Table
    if (pool) {
      try {
        const queryText = `
          INSERT INTO pending_market_feeds 
          (kobo_id, agent_name, market_hub, stall_name, merchant_type, store_type, category, item_name, unit_measurement, price_ngn, raw_price_logged, geopoint, raw_payload, anomaly_flagged, ai_notes, status, submitted_at)
          VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, 'PENDING', $16)
          ON CONFLICT (kobo_id) DO UPDATE SET
            agent_name = EXCLUDED.agent_name,
            market_hub = EXCLUDED.market_hub,
            stall_name = EXCLUDED.stall_name,
            merchant_type = EXCLUDED.merchant_type,
            store_type = EXCLUDED.store_type,
            category = EXCLUDED.category,
            item_name = EXCLUDED.item_name,
            unit_measurement = EXCLUDED.unit_measurement,
            price_ngn = EXCLUDED.price_ngn,
            raw_price_logged = EXCLUDED.raw_price_logged,
            geopoint = EXCLUDED.geopoint,
            raw_payload = EXCLUDED.raw_payload
          RETURNING id;
        `;

        const values = [
          record.kobo_id,
          record.agent_name,
          record.market_hub,
          record.stall_name,
          record.merchant_type,
          record.store_type,
          record.category,
          record.item_name,
          record.unit_measurement,
          record.price_ngn,
          record.raw_price_logged,
          record.geopoint,
          record.raw_payload,
          false,
          record.ai_notes,
          record.submitted_at
        ];

        const result = await pool.query(queryText, values);
        if (result.rows[0]?.id) {
          record.id = result.rows[0].id;
        }
        console.log(`✅ Raw submission saved to pending_market_feeds table (DB ID: ${result.rows[0]?.id || 'OK'})`);
      } catch (dbErr) {
        console.warn('⚠️ Supabase persistence warning (using memory store):', dbErr.message);
      }
    }

    return res.status(200).json({
      success: true,
      status: 'success',
      message: 'Kobo webhook processed and saved to pending_market_feeds',
      kobo_id: record.kobo_id,
      submission: record
    });
  } catch (error) {
    console.error('❌ Live Ingestion Error:', error);
    return res.status(500).json({ success: false, error: 'Failed to process live submission', details: error.message });
  }
});

/**
 * ADMIN AUDIT: GET PENDING SUBMISSIONS QUEUE
 */
app.get('/v1/admin/pending-submissions', async (req, res) => {
  if (pool) {
    try {
      const { rows } = await pool.query(`
        SELECT * FROM pending_market_feeds 
        WHERE status = 'PENDING' 
        ORDER BY submitted_at DESC;
      `);
      return res.json({ success: true, count: rows.length, submissions: rows });
    } catch (err) {
      console.warn('⚠️ Database query failed, returning in-memory feeds:', err.message);
    }
  }

  const pending = inMemoryFeeds.filter(f => f.status === 'PENDING');
  return res.json({ success: true, count: pending.length, submissions: pending });
});

/**
 * ADMIN AUDIT: GET ALL SUBMISSIONS QUEUE (PENDING, PUBLISHED, REJECTED)
 */
app.get('/v1/admin/submissions', async (req, res) => {
  const statusFilter = req.query.status;
  if (pool) {
    try {
      let query = 'SELECT * FROM pending_market_feeds ORDER BY submitted_at DESC;';
      let values = [];
      if (statusFilter && statusFilter !== 'ALL') {
        query = 'SELECT * FROM pending_market_feeds WHERE status = $1 ORDER BY submitted_at DESC;';
        values = [statusFilter];
      }
      const { rows } = await pool.query(query, values);
      return res.json({ success: true, count: rows.length, submissions: rows });
    } catch (err) {
      console.warn('⚠️ Database query failed, returning in-memory feeds:', err.message);
    }
  }

  let result = inMemoryFeeds;
  if (statusFilter && statusFilter !== 'ALL') {
    result = inMemoryFeeds.filter(f => f.status === statusFilter);
  }
  return res.json({ success: true, count: result.length, submissions: result });
});

function normalizeMarketLocation(rawMarket) {
  const raw = String(rawMarket || '').trim();
  const lower = raw.toLowerCase();
  if (lower.includes('island') || lower.includes('eko') || lower.includes('isale') || lower.includes('lekki')) {
    return 'Isale Eko (Island)';
  }
  return 'Mile 12 (Mainland)';
}

async function upsertPublishedMarketPrice(entry) {
  const commodityName = String(entry.commodity_name || '').trim();
  if (!commodityName) return null;

  const marketLocation = normalizeMarketLocation(entry.market_location || entry.market_hub);
  const category = String(entry.category || 'Grains').trim() || 'Grains';
  const wholesaleUnit = String(entry.wholesale_unit || entry.unit_measurement || 'Unit').trim() || 'Unit';
  const microUnit = String(entry.micro_unit || 'Single Unit').trim() || 'Single Unit';
  const parsedConversion = Number(entry.conversion_factor);
  const conversionFactor = Number.isFinite(parsedConversion) && parsedConversion > 0 ? parsedConversion : 1.0;
  const wholesalePrice = Number(entry.wholesale_price);
  if (!Number.isFinite(wholesalePrice) || wholesalePrice <= 0) return null;

  const parsedRetail = Number(entry.retail_price);
  const retailPrice = Number.isFinite(parsedRetail) && parsedRetail > 0
    ? parsedRetail
    : wholesalePrice / conversionFactor;
  const updatedBy = String(entry.updated_by || 'Admin').trim() || 'Admin';
  const updatedAt = entry.updated_at || new Date().toISOString();

  const normalizedRecord = {
    commodity_name: commodityName,
    category,
    market_location: marketLocation,
    wholesale_unit: wholesaleUnit,
    micro_unit: microUnit,
    conversion_factor: conversionFactor,
    wholesale_price: wholesalePrice,
    retail_price: retailPrice,
    updated_by: updatedBy,
    updated_at: updatedAt
  };

  const memIdx = inMemoryMarketPrices.findIndex(
    p => p.commodity_name.toLowerCase() === commodityName.toLowerCase() &&
         p.market_location.toLowerCase() === marketLocation.toLowerCase()
  );
  if (memIdx >= 0) {
    inMemoryMarketPrices[memIdx] = { ...inMemoryMarketPrices[memIdx], ...normalizedRecord };
  } else {
    inMemoryMarketPrices.unshift(normalizedRecord);
  }

  if (pool) {
    try {
      const upsertQuery = `
        INSERT INTO published_market_prices
        (commodity_name, category, market_location, wholesale_unit, micro_unit, conversion_factor, wholesale_price, retail_price, updated_by, updated_at)
        VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
        ON CONFLICT (commodity_name, market_location) DO UPDATE SET
          category = EXCLUDED.category,
          wholesale_unit = EXCLUDED.wholesale_unit,
          micro_unit = EXCLUDED.micro_unit,
          conversion_factor = EXCLUDED.conversion_factor,
          wholesale_price = EXCLUDED.wholesale_price,
          retail_price = EXCLUDED.retail_price,
          updated_by = EXCLUDED.updated_by,
          updated_at = EXCLUDED.updated_at
        RETURNING *;
      `;
      const res = await pool.query(upsertQuery, [
        commodityName,
        category,
        marketLocation,
        wholesaleUnit,
        microUnit,
        conversionFactor,
        wholesalePrice,
        retailPrice,
        updatedBy,
        updatedAt
      ]);
      if (res.rows[0]) {
        return res.rows[0];
      }
    } catch (err) {
      console.warn('⚠️ Published price DB upsert warning (using memory store):', err.message);
    }
  }

  return normalizedRecord;
}

/**
 * PUBLIC LIVE MARKET PRICES FEED (ALL STORES & DEVICES)
 * Returns the latest admin-verified commodity prices for syncing public dashboards.
 */
app.get('/v1/market-prices', async (req, res) => {
  if (pool) {
    try {
      const { rows } = await pool.query(`
        SELECT commodity_name, category, market_location, wholesale_unit, micro_unit,
               conversion_factor, wholesale_price, retail_price, updated_by, updated_at
        FROM published_market_prices
        ORDER BY updated_at DESC;
      `);
      const lastUpdated = rows.length > 0 ? rows[0].updated_at : null;
      return res.json({
        success: true,
        count: rows.length,
        last_updated: lastUpdated,
        prices: rows
      });
    } catch (err) {
      console.warn('⚠️ Published prices query failed, returning in-memory prices:', err.message);
    }
  }

  const sorted = [...inMemoryMarketPrices].sort(
    (a, b) => new Date(b.updated_at).getTime() - new Date(a.updated_at).getTime()
  );
  return res.json({
    success: true,
    count: sorted.length,
    last_updated: sorted.length > 0 ? sorted[0].updated_at : null,
    prices: sorted
  });
});

/**
 * ADMIN MANUAL PRICE PUBLISH ENDPOINT
 * Publishes manual admin edits, WhatsApp Superagent updates, or approved user feedback globally.
 */
app.post('/v1/admin/market-prices', async (req, res) => {
  try {
    const rawItems = Array.isArray(req.body?.prices) ? req.body.prices : [req.body];
    const saved = [];

    for (const item of rawItems) {
      if (!item || typeof item !== 'object') continue;
      const result = await upsertPublishedMarketPrice(item);
      if (result) {
        saved.push(result);
      }
    }

    if (saved.length === 0) {
      return res.status(400).json({
        success: false,
        error: 'Invalid market price payload. Provide commodity_name, market_location, and positive wholesale_price.'
      });
    }

    return res.status(200).json({
      success: true,
      count: saved.length,
      prices: saved
    });
  } catch (err) {
    console.error('❌ Failed to publish market prices:', err);
    return res.status(500).json({ success: false, error: 'Failed to publish market prices', details: err.message });
  }
});

/**
 * ADMIN AUDIT: APPROVE AND PUBLISH
 */
app.post('/v1/admin/approve-submission', async (req, res) => {
  const {
    submission_id,
    admin_user,
    approved_price_ngn,
    notes,
    commodity_name,
    category,
    market_location,
    wholesale_unit,
    micro_unit,
    conversion_factor,
    retail_price
  } = req.body;
  const adminEmail = admin_user || 'Admin';

  // Update in-memory record
  const feed = inMemoryFeeds.find(f => f.kobo_id === submission_id || String(f.id) === String(submission_id));
  if (feed) {
    feed.status = 'PUBLISHED';
    feed.price_ngn = approved_price_ngn || feed.price_ngn;
    feed.reviewed_at = new Date().toISOString();
    feed.reviewed_by = adminEmail;
  }

  const auditEntry = {
    id: inMemoryAuditLogs.length + 1,
    submission_id,
    action: approved_price_ngn && approved_price_ngn !== feed?.raw_price_logged ? 'PRICE_OVERRIDE' : 'APPROVE',
    admin_user: adminEmail,
    commodity_name: commodity_name || feed?.item_name || 'Market Item',
    market_location: market_location || feed?.market_hub || 'Terminal Market',
    previous_status: 'PENDING',
    new_status: 'PUBLISHED',
    original_price_ngn: feed?.raw_price_logged || 0,
    approved_price_ngn: approved_price_ngn || feed?.price_ngn || 0,
    notes_or_reason: notes || 'Approved and published to live market index',
    timestamp: new Date().toISOString()
  };
  inMemoryAuditLogs.unshift(auditEntry);

  if (pool) {
    const client = await pool.connect();
    try {
      await client.query('BEGIN');

      const updateQuery = `
        UPDATE pending_market_feeds 
        SET status = 'PUBLISHED', price_ngn = COALESCE($1, price_ngn), reviewed_at = CURRENT_TIMESTAMP, reviewed_by = $2
        WHERE kobo_id = $3
        RETURNING *;
      `;
      const updateRes = await client.query(updateQuery, [approved_price_ngn || null, adminEmail, submission_id]);

      if (updateRes.rows.length > 0) {
        const row = updateRes.rows[0];
        const finalWholesalePrice = approved_price_ngn || row.price_ngn;
        const auditQuery = `
          INSERT INTO admin_audit_logs 
          (submission_id, action, admin_user, previous_status, new_status, original_price_ngn, approved_price_ngn, notes_or_reason)
          VALUES ($1, $2, $3, 'PENDING', 'PUBLISHED', $4, $5, $6);
        `;
        await client.query(auditQuery, [
          submission_id,
          auditEntry.action,
          adminEmail,
          row.raw_price_logged,
          finalWholesalePrice,
          notes || 'Approved for publication'
        ]);
        await client.query('COMMIT');

        await upsertPublishedMarketPrice({
          commodity_name: commodity_name || row.item_name,
          category: category || row.category,
          market_location: market_location || row.market_hub,
          wholesale_unit: wholesale_unit || row.unit_measurement,
          micro_unit: micro_unit || 'Single Unit',
          conversion_factor: conversion_factor || 1.0,
          wholesale_price: finalWholesalePrice,
          retail_price: retail_price,
          updated_by: `Kobo Field Scout (${adminEmail})`
        });

        return res.json({ success: true, message: 'Submission approved and published', record: row });
      }

      await client.query('COMMIT');
    } catch (err) {
      await client.query('ROLLBACK');
      console.warn('⚠️ Supabase approve update warning:', err.message);
    } finally {
      client.release();
    }
  }

  if (feed) {
    await upsertPublishedMarketPrice({
      commodity_name: commodity_name || feed.item_name,
      category: category || feed.category,
      market_location: market_location || feed.market_hub,
      wholesale_unit: wholesale_unit || feed.unit_measurement,
      micro_unit: micro_unit || 'Single Unit',
      conversion_factor: conversion_factor || 1.0,
      wholesale_price: approved_price_ngn || feed.price_ngn,
      retail_price: retail_price,
      updated_by: `Kobo Field Scout (${adminEmail})`
    });
    return res.json({ success: true, message: 'Submission approved and published', record: feed });
  }

  if (commodity_name && (approved_price_ngn || 0) > 0) {
    await upsertPublishedMarketPrice({
      commodity_name,
      category: category || 'Grains',
      market_location: market_location || 'Mile 12 (Mainland)',
      wholesale_unit: wholesale_unit || 'Unit',
      micro_unit: micro_unit || 'Single Unit',
      conversion_factor: conversion_factor || 1.0,
      wholesale_price: approved_price_ngn,
      retail_price: retail_price,
      updated_by: `Kobo Field Scout (${adminEmail})`
    });
  }

  return res.json({ success: true, message: 'Submission approved and recorded', record: { kobo_id: submission_id, status: 'PUBLISHED' } });
});

/**
 * ADMIN AUDIT: REJECT SUBMISSION
 */
app.post('/v1/admin/reject-submission', async (req, res) => {
  const { submission_id, admin_user, rejection_reason } = req.body;
  const adminEmail = admin_user || 'Admin';

  const feed = inMemoryFeeds.find(f => f.kobo_id === submission_id || String(f.id) === String(submission_id));
  if (feed) {
    feed.status = 'REJECTED';
    feed.reviewed_at = new Date().toISOString();
    feed.reviewed_by = adminEmail;
    feed.ai_notes = `${feed.ai_notes || ''} | REJECTED: ${rejection_reason || 'Rejected by Admin'}`;
  }

  const auditEntry = {
    id: inMemoryAuditLogs.length + 1,
    submission_id,
    action: 'REJECT',
    admin_user: adminEmail,
    commodity_name: feed?.item_name || 'Market Item',
    market_location: feed?.market_hub || 'Terminal Market',
    previous_status: 'PENDING',
    new_status: 'REJECTED',
    original_price_ngn: feed?.raw_price_logged || 0,
    approved_price_ngn: null,
    notes_or_reason: rejection_reason || 'Rejected by Admin',
    timestamp: new Date().toISOString()
  };
  inMemoryAuditLogs.unshift(auditEntry);

  if (pool) {
    const client = await pool.connect();
    try {
      await client.query('BEGIN');

      const updateQuery = `
        UPDATE pending_market_feeds 
        SET status = 'REJECTED', reviewed_at = CURRENT_TIMESTAMP, reviewed_by = $2
        WHERE kobo_id = $3
        RETURNING *;
      `;
      const updateRes = await client.query(updateQuery, [rejection_reason, adminEmail, submission_id]);

      if (updateRes.rows.length > 0) {
        const row = updateRes.rows[0];
        const auditQuery = `
          INSERT INTO admin_audit_logs 
          (submission_id, action, admin_user, previous_status, new_status, original_price_ngn, approved_price_ngn, notes_or_reason)
          VALUES ($1, 'REJECT', $2, 'PENDING', 'REJECTED', $3, NULL, $4);
        `;
        await client.query(auditQuery, [
          submission_id,
          adminEmail,
          row.raw_price_logged,
          rejection_reason || 'Rejected by Admin'
        ]);
        await client.query('COMMIT');
        return res.json({ success: true, message: 'Submission rejected', record: row });
      }

      await client.query('COMMIT');
    } catch (err) {
      await client.query('ROLLBACK');
      console.warn('⚠️ Supabase reject update warning:', err.message);
    } finally {
      client.release();
    }
  }

  if (feed) {
    return res.json({ success: true, message: 'Submission rejected', record: feed });
  }

  return res.json({ success: true, message: 'Submission rejected and recorded', record: { kobo_id: submission_id, status: 'REJECTED' } });
});

/**
 * ADMIN AUDIT: GET AUDIT TRAIL LOGS
 */
app.get('/v1/admin/audit-logs', async (req, res) => {
  if (pool) {
    try {
      const { rows } = await pool.query(`
        SELECT * FROM admin_audit_logs 
        ORDER BY created_at DESC 
        LIMIT 100;
      `);
      return res.json({ success: true, count: rows.length, audit_logs: rows });
    } catch (err) {
      console.warn('⚠️ Database query failed, returning in-memory audit logs:', err.message);
    }
  }

  return res.json({ success: true, count: inMemoryAuditLogs.length, audit_logs: inMemoryAuditLogs });
});

/**
 * HEALTH CHECK
 */
app.get('/health', (req, res) => {
  res.json({ status: 'ok', service: 'NairaGuard Trade Intelligence Engine' });
});

const PORT = process.env.PORT || 5050;
app.listen(PORT, () => {
  console.log(`🚀 NairaGuard Trade Intelligence Server listening on port ${PORT}`);
});

export default app;
