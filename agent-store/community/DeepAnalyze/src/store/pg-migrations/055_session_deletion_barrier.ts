import type { PGMigration } from "../pg";

/** Permanent deletion fences. Session IDs are never reusable, including by another tenant. */
export const migration: PGMigration = {
  version: 55,
  name: "session_deletion_barrier",
  sql: `
CREATE TABLE IF NOT EXISTS session_deletion_tombstones (
  session_id TEXT PRIMARY KEY,
  tenant_id TEXT NOT NULL,
  deleted_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- A pre-existing row is locked/updated, not just an inserted tombstone. Thus a
-- writer using an older REPEATABLE READ snapshot gets a serialization failure
-- instead of overlooking a deletion committed while it waited for the lock.
CREATE TABLE IF NOT EXISTS session_write_serializers (
  session_id TEXT PRIMARY KEY,
  deleted BOOLEAN NOT NULL DEFAULT false
);
ALTER TABLE session_write_serializers ENABLE ROW LEVEL SECURITY;
ALTER TABLE session_write_serializers FORCE ROW LEVEL SECURITY;
CREATE POLICY session_serializer_system ON session_write_serializers FOR ALL
  USING(current_setting('app.current_org',true)='*') WITH CHECK(current_setting('app.current_org',true)='*');
CREATE TABLE IF NOT EXISTS session_todo_bindings (
  todo_key TEXT NOT NULL,
  session_id TEXT NOT NULL,
  tenant_id TEXT NOT NULL,
  PRIMARY KEY(todo_key,session_id)
);
CREATE TABLE IF NOT EXISTS session_child_bindings (
  kind TEXT NOT NULL,
  child_id TEXT NOT NULL,
  session_id TEXT NOT NULL,
  tenant_id TEXT NOT NULL,
  PRIMARY KEY(kind,child_id)
);
CREATE INDEX IF NOT EXISTS session_todo_bindings_session ON session_todo_bindings(session_id);
ALTER TABLE session_deletion_tombstones ENABLE ROW LEVEL SECURITY;
ALTER TABLE session_deletion_tombstones FORCE ROW LEVEL SECURITY;
ALTER TABLE session_todo_bindings ENABLE ROW LEVEL SECURITY;
ALTER TABLE session_todo_bindings FORCE ROW LEVEL SECURITY;
ALTER TABLE session_child_bindings ENABLE ROW LEVEL SECURITY;
ALTER TABLE session_child_bindings FORCE ROW LEVEL SECURITY;
DO $policies$
DECLARE t TEXT;
BEGIN
  FOREACH t IN ARRAY ARRAY['session_deletion_tombstones','session_todo_bindings','session_child_bindings'] LOOP
    EXECUTE format('CREATE POLICY deletion_fence_read ON %I FOR SELECT USING (tenant_id = current_setting(''app.current_org'',true) OR current_setting(''app.current_org'',true) = ''*'')',t);
    EXECUTE format('CREATE POLICY deletion_fence_write ON %I FOR ALL USING (current_setting(''app.current_org'',true) = ''*'') WITH CHECK (current_setting(''app.current_org'',true) = ''*'')',t);
  END LOOP;
END $policies$;

CREATE OR REPLACE FUNCTION session_deletion_check(sid TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $guard$
DECLARE old_org TEXT := current_setting('app.current_org',true); is_deleted BOOLEAN;
BEGIN
  IF sid IS NULL THEN RETURN; END IF;
  -- Every writer and the owned deletion helper use this exact lock namespace.
  PERFORM pg_advisory_xact_lock(hashtextextended('da.session:' || sid, 0));
  PERFORM set_config('app.current_org','*',true);
  INSERT INTO session_write_serializers(session_id) VALUES(sid) ON CONFLICT DO NOTHING;
  SELECT deleted INTO is_deleted FROM session_write_serializers WHERE session_id=sid FOR UPDATE;
  IF is_deleted OR EXISTS(SELECT 1 FROM session_deletion_tombstones WHERE session_id=sid) THEN
    RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='session_deleted', MESSAGE='DA_SESSION_DELETED';
  END IF;
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
END $guard$;

CREATE OR REPLACE FUNCTION session_deletion_bind(sid TEXT, tid TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $bind$
DECLARE old_org TEXT := current_setting('app.current_org',true); safe_tenant TEXT;
BEGIN
  PERFORM set_config('app.current_org','*',true);
  safe_tenant := regexp_replace(coalesce(tid,''),'[^a-zA-Z0-9_-]+','_','g');
  IF safe_tenant = '' OR safe_tenant ~ '^_+$' THEN safe_tenant := 'null'; END IF;
  INSERT INTO session_todo_bindings(todo_key,session_id,tenant_id)
    VALUES(sid || ':todo',sid,coalesce(tid,'default-user')) ON CONFLICT DO NOTHING;
  IF coalesce(tid,'') <> '' THEN
    INSERT INTO session_todo_bindings(todo_key,session_id,tenant_id)
      VALUES(safe_tenant || ':' || sid || ':todo',sid,tid) ON CONFLICT DO NOTHING;
  END IF;
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
END $bind$;

CREATE OR REPLACE FUNCTION capture_session_deletion() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $capture$
DECLARE old_org TEXT := current_setting('app.current_org',true);
BEGIN
  PERFORM pg_advisory_xact_lock(hashtextextended('da.session:' || OLD.id,0));
  PERFORM session_deletion_bind(OLD.id,OLD.tenant_id);
  PERFORM set_config('app.current_org','*',true);
  INSERT INTO session_write_serializers(session_id,deleted) VALUES(OLD.id,true)
    ON CONFLICT(session_id) DO UPDATE SET deleted=true;
  INSERT INTO session_deletion_tombstones(session_id,tenant_id)
    VALUES(OLD.id,coalesce(OLD.tenant_id,'default-user')) ON CONFLICT DO NOTHING;
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
  RETURN OLD;
END $capture$;

CREATE OR REPLACE FUNCTION guard_session_write() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $direct$
DECLARE sid TEXT; tid TEXT; session_tenant TEXT; supplied_tenant TEXT; old_org TEXT := current_setting('app.current_org',true);
BEGIN
  IF NOT (to_jsonb(NEW) ? (CASE WHEN TG_TABLE_NAME='sessions' THEN 'id' ELSE 'session_id' END)) THEN
    RAISE EXCEPTION USING ERRCODE='42703', MESSAGE='Session association column missing';
  END IF;
  sid := CASE WHEN TG_TABLE_NAME='sessions' THEN to_jsonb(NEW)->>'id' ELSE to_jsonb(NEW)->>'session_id' END;
  IF sid IS NULL AND TG_TABLE_NAME<>'agent_tasks' THEN
    RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='session_identity_required', MESSAGE='Session association required';
  END IF;
  IF TG_OP='UPDATE' THEN
    IF (CASE WHEN TG_TABLE_NAME='sessions' THEN to_jsonb(OLD)->>'id' ELSE to_jsonb(OLD)->>'session_id' END) IS DISTINCT FROM sid THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='session_identity_immutable', MESSAGE='Session association is immutable';
    END IF;
    IF to_jsonb(OLD)->>'id' IS DISTINCT FROM to_jsonb(NEW)->>'id' THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='child_identity_immutable', MESSAGE='Record identity is immutable';
    END IF;
  END IF;
  PERFORM session_deletion_check(sid);
  PERFORM set_config('app.current_org','*',true);
  SELECT tenant_id INTO session_tenant FROM sessions WHERE id=sid;
  supplied_tenant := to_jsonb(NEW)->>'tenant_id';
  IF session_tenant IS NOT NULL AND supplied_tenant IS NOT NULL AND session_tenant<>supplied_tenant THEN
    RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='session_tenant_mismatch', MESSAGE='Session tenant association mismatch';
  END IF;
  IF session_tenant IS NOT NULL AND coalesce(old_org,'') NOT IN ('','*') AND session_tenant<>old_org THEN
    RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='Session tenant access denied';
  END IF;
  IF TG_TABLE_NAME='sessions' THEN PERFORM session_deletion_bind(sid,NEW.tenant_id); END IF;
  IF sid IS NOT NULL AND TG_TABLE_NAME IN ('workflows','agent_tasks','reports') THEN
    tid := coalesce(session_tenant,supplied_tenant,nullif(old_org,'*'),'default-user');
    INSERT INTO session_child_bindings(kind,child_id,session_id,tenant_id)
      VALUES(TG_TABLE_NAME,NEW.id,sid,tid) ON CONFLICT DO NOTHING;
    IF EXISTS(SELECT 1 FROM session_child_bindings WHERE kind=TG_TABLE_NAME AND child_id=NEW.id AND session_id<>sid) THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='session_identity_immutable', MESSAGE='Child session identity is immutable';
    END IF;
  END IF;
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
  RETURN NEW;
END $direct$;

CREATE OR REPLACE FUNCTION guard_session_child_write() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $child$
DECLARE sid TEXT; binding RECORD; candidates INTEGER := 0; old_org TEXT := current_setting('app.current_org',true);
BEGIN
  PERFORM set_config('app.current_org','*',true);
  IF TG_TABLE_NAME='workflow_logs' THEN
    FOR binding IN SELECT DISTINCT session_id FROM (
      SELECT session_id FROM workflows WHERE id=NEW.workflow_id
      UNION ALL SELECT session_id FROM agent_tasks WHERE id=NEW.workflow_id
      UNION ALL SELECT session_id FROM session_child_bindings WHERE child_id=NEW.workflow_id AND kind IN ('workflows','agent_tasks')
    ) parents WHERE session_id IS NOT NULL ORDER BY session_id LOOP
      candidates := candidates + 1;
      PERFORM session_deletion_check(binding.session_id);
    END LOOP;
    IF candidates>1 THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='workflow_parent_ambiguous', MESSAGE='Workflow parent is ambiguous';
    END IF;
    SELECT session_id INTO sid FROM workflows WHERE id=NEW.workflow_id;
    IF sid IS NULL THEN SELECT session_id INTO sid FROM agent_tasks WHERE id=NEW.workflow_id; END IF;
    -- Production record writer is FIFO started -> logs -> finished. Reject NEW
    -- orphan logs, without deleting pre-existing historical orphan rows.
    IF sid IS NULL THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='workflow_parent_missing', MESSAGE='Workflow parent missing';
    END IF;
  ELSIF TG_TABLE_NAME='report_references' THEN
    SELECT session_id INTO sid FROM reports WHERE id=NEW.report_id;
    IF sid IS NULL THEN SELECT session_id INTO sid FROM session_child_bindings WHERE kind='reports' AND child_id=NEW.report_id; END IF;
    IF sid IS NULL THEN
      RAISE EXCEPTION USING ERRCODE='23514', CONSTRAINT='report_parent_missing', MESSAGE='Report parent missing';
    END IF;
  ELSE
    FOR binding IN SELECT session_id FROM session_todo_bindings WHERE todo_key=NEW.k ORDER BY session_id LOOP
      PERFORM session_deletion_check(binding.session_id);
    END LOOP;
    -- Non-session KV keys and legacy stand-alone engine sessions remain valid.
    PERFORM set_config('app.current_org',coalesce(old_org,''),true);
    RETURN NEW;
  END IF;
  PERFORM session_deletion_check(sid);
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
  RETURN NEW;
END $child$;

CREATE OR REPLACE FUNCTION guard_ambiguous_todo_delete() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $todo_delete$
DECLARE old_org TEXT := current_setting('app.current_org',true); owners INTEGER;
BEGIN
  PERFORM set_config('app.current_org','*',true);
  SELECT count(DISTINCT session_id) INTO owners FROM session_todo_bindings WHERE todo_key=OLD.k;
  PERFORM set_config('app.current_org',coalesce(old_org,''),true);
  -- Preserve an inherently ambiguous legacy row even when the deleting
  -- caller's tenant RLS would hide the other session's binding.
  IF owners>1 THEN RETURN NULL; END IF;
  RETURN OLD;
END $todo_delete$;

DO $triggers$
DECLARE t TEXT;
BEGIN
  FOREACH t IN ARRAY ARRAY['sessions','messages','agent_tasks','workflows','session_memory','reports'] LOOP
    EXECUTE format('CREATE TRIGGER session_write_fence BEFORE INSERT OR UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION guard_session_write()',t);
  END LOOP;
  FOREACH t IN ARRAY ARRAY['workflow_logs','report_references','agent_todos'] LOOP
    EXECUTE format('CREATE TRIGGER session_child_write_fence BEFORE INSERT OR UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION guard_session_child_write()',t);
  END LOOP;
END $triggers$;
CREATE TRIGGER session_delete_fence BEFORE DELETE ON sessions FOR EACH ROW EXECUTE FUNCTION capture_session_deletion();
CREATE TRIGGER session_todo_delete_disambiguation BEFORE DELETE ON agent_todos FOR EACH ROW EXECUTE FUNCTION guard_ambiguous_todo_delete();

-- Retain only exact key -> session identity metadata; no todo contents or prompts.
DO $backfill$
DECLARE r RECORD;
BEGIN
  FOR r IN SELECT id,tenant_id FROM sessions LOOP
    PERFORM session_deletion_bind(r.id,r.tenant_id);
    INSERT INTO session_write_serializers(session_id) VALUES(r.id) ON CONFLICT DO NOTHING;
  END LOOP;
  INSERT INTO session_child_bindings(kind,child_id,session_id,tenant_id)
    SELECT 'workflows',w.id,w.session_id,coalesce(s.tenant_id,'default-user') FROM workflows w LEFT JOIN sessions s ON s.id=w.session_id
    UNION ALL SELECT 'agent_tasks',id,session_id,coalesce(tenant_id,'default-user') FROM agent_tasks WHERE session_id IS NOT NULL
    UNION ALL SELECT 'reports',id,session_id,coalesce(tenant_id,'default-user') FROM reports ON CONFLICT DO NOTHING;
END $backfill$;
-- Do not resolve definer-owned objects via an attacker-created temporary table.
DO $paths$
DECLARE fn TEXT;
BEGIN
  FOREACH fn IN ARRAY ARRAY['session_deletion_check(text)','session_deletion_bind(text,text)','capture_session_deletion()','guard_session_write()','guard_session_child_write()','guard_ambiguous_todo_delete()'] LOOP
    EXECUTE format('ALTER FUNCTION %s SET search_path TO pg_catalog, %I, pg_temp',fn,current_schema());
  END LOOP;
END $paths$;
REVOKE ALL ON FUNCTION session_deletion_check(TEXT), session_deletion_bind(TEXT,TEXT),
  capture_session_deletion(), guard_session_write(), guard_session_child_write(), guard_ambiguous_todo_delete() FROM PUBLIC;
`,
};
