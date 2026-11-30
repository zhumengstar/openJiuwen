import type { PGMigration } from "../pg.js";

/** Tenant-private skills and a transactionally recorded reconcile outbox. */
export const migration: PGMigration = {
  version: 53,
  name: "skill_tenant_sync",
  sql: `
ALTER TABLE agent_skills ALTER COLUMN tenant_id DROP NOT NULL;
ALTER TABLE agent_skills DROP CONSTRAINT IF EXISTS agent_skills_name_key;
ALTER TABLE agent_skills DROP CONSTRAINT IF EXISTS agent_skills_name_source_unique;
ALTER TABLE agent_skills ADD CONSTRAINT agent_skills_tenant_name_source_unique
  UNIQUE (tenant_id, name, source);
CREATE UNIQUE INDEX IF NOT EXISTS agent_skills_shared_builtin_unique
  ON agent_skills(name, source) WHERE tenant_id IS NULL AND source = 'builtin';
-- Never turn historical tenant-owned hub/plugin/builtin rows into shared rows.
ALTER TABLE agent_skills ADD CONSTRAINT agent_skills_null_owner_builtin_only
  CHECK (tenant_id IS NOT NULL OR source = 'builtin') NOT VALID;
DROP POLICY IF EXISTS tenant_isolation ON agent_skills;
ALTER TABLE agent_skills ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_skills FORCE ROW LEVEL SECURITY;
CREATE POLICY skill_tenant_select ON agent_skills FOR SELECT
  USING (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
    OR (tenant_id IS NULL AND source = 'builtin'));
CREATE POLICY skill_tenant_insert ON agent_skills FOR INSERT
  WITH CHECK (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true));
CREATE POLICY skill_tenant_update ON agent_skills FOR UPDATE
  USING (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true))
  WITH CHECK (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true));
CREATE POLICY skill_tenant_delete ON agent_skills FOR DELETE
  USING (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true));

CREATE TABLE skill_sync_state (
  tenant_id TEXT PRIMARY KEY,
  desired_generation BIGINT NOT NULL DEFAULT 1,
  applied_generation BIGINT NOT NULL DEFAULT 0,
  applied_revision TEXT,
  tombstones JSONB NOT NULL DEFAULT '[]',
  attempts INTEGER NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  lease_token TEXT,
  lease_until TIMESTAMPTZ,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX skill_sync_due ON skill_sync_state(next_attempt_at)
  WHERE desired_generation > applied_generation;
ALTER TABLE skill_sync_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE skill_sync_state FORCE ROW LEVEL SECURITY;
CREATE POLICY skill_sync_select ON skill_sync_state FOR SELECT
  USING (coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true));
CREATE POLICY skill_sync_insert ON skill_sync_state FOR INSERT
  WITH CHECK (current_setting('app.current_org', true) = '*');
CREATE POLICY skill_sync_update ON skill_sync_state FOR UPDATE
  USING (current_setting('app.current_org', true) = '*')
  WITH CHECK (current_setting('app.current_org', true) = '*');
CREATE POLICY skill_sync_delete ON skill_sync_state FOR DELETE
  USING (current_setting('app.current_org', true) = '*');

CREATE FUNCTION enqueue_skill_sync(p_tenant TEXT, p_tombstone JSONB DEFAULT '[]')
RETURNS VOID LANGUAGE plpgsql SECURITY DEFINER AS $$
DECLARE previous_org TEXT := coalesce(current_setting('app.current_org', true), '*');
BEGIN
  IF p_tenant IS NULL OR p_tenant = '' THEN RETURN; END IF;
  -- Only the trusted trigger may enqueue a tenant mutation. The caller's tenant
  -- remains read-only on outbox state, even when it owns the mutated skill.
  PERFORM set_config('app.current_org', '*', true);
  INSERT INTO skill_sync_state(tenant_id, tombstones) VALUES(p_tenant, p_tombstone)
  ON CONFLICT(tenant_id) DO UPDATE SET
    desired_generation = skill_sync_state.desired_generation + 1,
    tombstones = (SELECT coalesce(jsonb_agg(value), '[]'::jsonb) FROM
      (SELECT value FROM jsonb_array_elements(skill_sync_state.tombstones || EXCLUDED.tombstones)
        WITH ORDINALITY AS e(value, n) ORDER BY n DESC LIMIT 256) bounded),
    next_attempt_at = now(), updated_at = now();
  PERFORM set_config('app.current_org', previous_org, true);
EXCEPTION WHEN OTHERS THEN
  PERFORM set_config('app.current_org', previous_org, true);
  RAISE;
END $$;

CREATE FUNCTION capture_skill_sync() RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER AS $$
DECLARE owner TEXT; marker JSONB := '[]'; target RECORD;
BEGIN
  IF TG_OP IN ('DELETE', 'UPDATE') THEN
    owner := OLD.tenant_id;
    IF TG_OP = 'DELETE' OR OLD.name IS DISTINCT FROM NEW.name
       OR OLD.tenant_id IS DISTINCT FROM NEW.tenant_id THEN
      marker := jsonb_build_array(jsonb_build_object('id', OLD.id, 'name', OLD.name, 'source', OLD.source));
    END IF;
    IF owner IS NOT NULL THEN PERFORM enqueue_skill_sync(owner, marker); END IF;
  END IF;
  IF TG_OP = 'INSERT' OR (TG_OP = 'UPDATE' AND NEW.tenant_id IS DISTINCT FROM OLD.tenant_id) THEN
    PERFORM enqueue_skill_sync(NEW.tenant_id);
  END IF;
  -- A shared builtin changes every known tenant's effective snapshot.
  IF (TG_OP <> 'DELETE' AND NEW.tenant_id IS NULL)
     OR (TG_OP <> 'INSERT' AND OLD.tenant_id IS NULL) THEN
    FOR target IN SELECT tenant_id FROM skill_sync_state LOOP
      PERFORM enqueue_skill_sync(target.tenant_id, marker);
    END LOOP;
  END IF;
  RETURN NULL;
END $$;
-- Resolve helpers against the migration's actual schema, never a caller's path.
DO $scope$ DECLARE owner_schema TEXT := current_schema(); BEGIN
  EXECUTE format('ALTER FUNCTION %I.enqueue_skill_sync(text,jsonb) SET search_path = pg_catalog, %I', owner_schema, owner_schema);
  EXECUTE format('ALTER FUNCTION %I.capture_skill_sync() SET search_path = pg_catalog, %I', owner_schema, owner_schema);
END $scope$;
REVOKE ALL ON FUNCTION enqueue_skill_sync(TEXT, JSONB) FROM PUBLIC;
REVOKE ALL ON FUNCTION capture_skill_sync() FROM PUBLIC;
CREATE TRIGGER agent_skills_sync AFTER INSERT OR UPDATE OR DELETE ON agent_skills
  FOR EACH ROW EXECUTE FUNCTION capture_skill_sync();
INSERT INTO skill_sync_state(tenant_id)
  SELECT DISTINCT tenant_id FROM agent_skills WHERE tenant_id IS NOT NULL
  ON CONFLICT DO NOTHING;
`,
};
