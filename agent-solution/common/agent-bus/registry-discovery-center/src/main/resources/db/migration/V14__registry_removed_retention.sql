-- V14: REMOVED registry entry retention (issue #217)
--
-- agent_registry_mvp rows stay in the REMOVED lifecycle state forever unless
-- reclaimed. This column records when an entry entered REMOVED so a periodic
-- reaper can physically delete entries whose retention window has elapsed
-- (default 7 days, rdc.deployment-discovery.removed-retention).

ALTER TABLE agent_registry_mvp ADD COLUMN IF NOT EXISTS removed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_agent_registry_mvp_removed_retention
    ON agent_registry_mvp (removed_at)
    WHERE lifecycle_status = 'REMOVED' AND removed_at IS NOT NULL;
