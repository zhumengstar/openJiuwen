-- V15: FEAT-048 unified API v2 agent-level card snapshot
--
-- The unified registration face (A1) refreshes the agent card together with
-- the instance upsert, but the card must stay readable after every instance
-- of the agent deregisters (A3 deletes instance rows only — FEAT-048 L2 §3.6
-- "实例全下线卡仍可读", §5.2 card mapping). agent_registry_mvp carries the
-- card per instance row, so the v2 face keeps a dedicated agent-level
-- snapshot table: PK (tenant_id, agent_id), refreshed on every A1, never
-- touched by A3.

CREATE TABLE registry_v2_card_snapshot (
    tenant_id   VARCHAR(64)  NOT NULL,
    agent_id    VARCHAR(128) NOT NULL,
    agent_name  VARCHAR(128) NOT NULL,
    -- TEXT (not JSONB): the unified API stores the client's rawJson byte-exact
    -- and echoes it back verbatim on D2/D3; jsonb normalization would reorder
    -- keys and break byte fidelity.
    card_json   TEXT         NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, agent_id)
);

ALTER TABLE registry_v2_card_snapshot ENABLE ROW LEVEL SECURITY;

CREATE POLICY registry_v2_card_snapshot_tenant_isolation ON registry_v2_card_snapshot
    USING (tenant_id = current_setting('app.tenant_id', true));
