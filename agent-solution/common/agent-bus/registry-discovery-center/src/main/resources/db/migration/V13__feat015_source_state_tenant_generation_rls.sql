-- V13: per-tenant source state + provider generation watermark + RLS FORCE
--
-- Closes issues #212/#213/#214:
--   * registry_source_state becomes per-tenant: PK (tenant_id, source_id),
--     so tenants sharing a sourceId keep independent revision watermarks,
--     fingerprints and freshness (no cross-tenant pollution).
--   * source_generation distinguishes provider boot epochs (issue #213):
--     the watermark compares (generation, revision) as an ordered pair, so a
--     provider restart (new generation, revision restarted at a small value)
--     is never rejected as permanently stale.
--   * FORCE ROW LEVEL SECURITY on all tenant tables: the application user is
--     the table owner, and PostgreSQL owners bypass plain RLS. FORCE makes the
--     policies bind for the application connection; superuser (test) sessions
--     remain exempt. Cross-tenant background maintenance (lease/drain scans,
--     source-failure marking, REMOVED TTL cleanup) runs with the explicit
--     app.rdc_maintenance context granted by the *_maintenance policies.

-- Re-home existing watermark rows: they carry no tenant identity and guessing
-- one would risk cross-tenant state reuse. Dropping them is safe — the next
-- successful snapshot reprocesses idempotently and re-establishes the watermark.
DELETE FROM registry_source_state;

ALTER TABLE registry_source_state ADD COLUMN tenant_id VARCHAR(64);
ALTER TABLE registry_source_state ADD COLUMN source_generation BIGINT NOT NULL DEFAULT 0;
ALTER TABLE registry_source_state ALTER COLUMN tenant_id SET NOT NULL;

ALTER TABLE registry_source_state DROP CONSTRAINT registry_source_state_pkey;
ALTER TABLE registry_source_state ADD PRIMARY KEY (tenant_id, source_id);

CREATE INDEX IF NOT EXISTS idx_registry_source_state_source
    ON registry_source_state (source_id);

ALTER TABLE registry_source_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE registry_source_state FORCE ROW LEVEL SECURITY;

CREATE POLICY registry_source_state_tenant_isolation ON registry_source_state
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

CREATE POLICY registry_source_state_maintenance ON registry_source_state
    USING (current_setting('app.rdc_maintenance', true) = 'true');

-- FORCE the existing tenant policies so the app connection (table owner)
-- can no longer bypass them (issue #214).
ALTER TABLE agent_registry_mvp FORCE ROW LEVEL SECURITY;
ALTER TABLE agent_card_registration FORCE ROW LEVEL SECURITY;
ALTER TABLE agent_card_source_ref FORCE ROW LEVEL SECURITY;

-- Explicit escape hatch for cross-tenant background maintenance jobs
-- (lease/drain sweeps, probe scan, source-failure marking, REMOVED TTL
-- cleanup). Only reachable from ReconciliationService / MvpHealthProbeScheduler
-- via JdbcAgentRegistryRepository.withMaintenanceScope(); user-driven paths
-- never set app.rdc_maintenance and stay strictly tenant-filtered.
CREATE POLICY agent_registry_mvp_maintenance ON agent_registry_mvp
    USING (current_setting('app.rdc_maintenance', true) = 'true');

CREATE POLICY agent_card_registration_maintenance ON agent_card_registration
    USING (current_setting('app.rdc_maintenance', true) = 'true');

CREATE POLICY agent_card_source_ref_maintenance ON agent_card_source_ref
    USING (current_setting('app.rdc_maintenance', true) = 'true');
