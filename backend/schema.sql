-- ========================================================================
-- NairaGuard Database Schema Migration: processed_transaction_refs
-- Purpose: Idempotency & Double-Credit Prevention for SquadCo Webhooks
-- ========================================================================

CREATE TABLE IF NOT EXISTS processed_transaction_refs (
    transaction_ref VARCHAR(128) PRIMARY KEY,
    event VARCHAR(64) NOT NULL,
    email VARCHAR(255) NOT NULL,
    amount_kobo BIGINT NOT NULL,
    tier VARCHAR(32) NOT NULL DEFAULT 'PLUS',
    status VARCHAR(32) NOT NULL DEFAULT 'PROCESSED',
    processed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Index on subscriber email for rapid subscription lookups and audits
CREATE INDEX IF NOT EXISTS idx_processed_tx_email ON processed_transaction_refs(email);
CREATE INDEX IF NOT EXISTS idx_processed_tx_status ON processed_transaction_refs(status);

-- ========================================================================
-- NairaGuard Database Schema Migration: pending_market_feeds
-- Purpose: Ingestion queue for field scout entries via Kobo FOMO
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
    raw_payload TEXT,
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

-- ========================================================================
-- NairaGuard Database Schema Migration: admin_audit_logs
-- Purpose: Tamper-evident audit trail for regulatory compliance & accountability
-- ========================================================================

CREATE TABLE IF NOT EXISTS admin_audit_logs (
    id BIGSERIAL PRIMARY KEY,
    submission_id VARCHAR(100) NOT NULL,
    action VARCHAR(32) NOT NULL,            -- 'APPROVE' or 'REJECT'
    admin_user VARCHAR(120) NOT NULL,        -- Admin identifier or email
    previous_status VARCHAR(32) NOT NULL,   -- e.g. 'PENDING'
    new_status VARCHAR(32) NOT NULL,        -- 'PUBLISHED' or 'REJECTED'
    original_price_ngn INTEGER,             -- Scout reported price
    approved_price_ngn INTEGER,             -- Admin adjusted/published price
    notes_or_reason TEXT,                   -- Admin audit reason or correction explanation
    ip_address VARCHAR(64),                 -- Client IP for non-repudiation
    user_agent TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_audit_submission_id ON admin_audit_logs(submission_id);
CREATE INDEX IF NOT EXISTS idx_audit_admin_user ON admin_audit_logs(admin_user);
CREATE INDEX IF NOT EXISTS idx_audit_action ON admin_audit_logs(action);
CREATE INDEX IF NOT EXISTS idx_audit_created_at ON admin_audit_logs(created_at DESC);

-- ========================================================================
-- NairaGuard Database Schema Migration: published_market_prices
-- Purpose: Authoritative live commodity price feed shared across all stores
-- ========================================================================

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
