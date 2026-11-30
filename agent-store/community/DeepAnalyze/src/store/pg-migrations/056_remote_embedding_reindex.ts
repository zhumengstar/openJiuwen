import type { PGMigration } from "../pg.js";

/** Configuration and its maintenance request commit atomically; setup never executes the request. */
export const migration: PGMigration = {
  version: 56,
  name: "remote_embedding_reindex",
  sql: `
CREATE OR REPLACE FUNCTION capture_embedding_reindex_request() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE previous_provider text; next_provider text; previous_config jsonb; next_config jsonb;
BEGIN
  IF NEW.key <> 'providers' THEN RETURN NEW; END IF;
  next_provider := coalesce(NEW.value->'defaults'->>'embedding','');
  SELECT jsonb_build_object('id',p->'id','endpoint',p->'endpoint','model',p->'model','dimension',p->'dimension','enabled',p->'enabled')
    INTO next_config FROM jsonb_array_elements(coalesce(NEW.value->'providers','[]'::jsonb)) p WHERE p->>'id'=next_provider LIMIT 1;
  IF TG_OP='UPDATE' THEN
    previous_provider := coalesce(OLD.value->'defaults'->>'embedding','');
    SELECT jsonb_build_object('id',p->'id','endpoint',p->'endpoint','model',p->'model','dimension',p->'dimension','enabled',p->'enabled')
      INTO previous_config FROM jsonb_array_elements(coalesce(OLD.value->'providers','[]'::jsonb)) p WHERE p->>'id'=previous_provider LIMIT 1;
  END IF;
  IF next_provider='' OR (next_provider=coalesce(previous_provider,'') AND next_config IS NOT DISTINCT FROM previous_config) THEN RETURN NEW; END IF;
  INSERT INTO settings(key,value,updated_at) VALUES('embedding_reindex_request',
    jsonb_build_object('generation',gen_random_uuid()::text,'providerId',next_provider,
      'providerRevision',md5(coalesce(next_config,'null'::jsonb)::text),'state','pending','requestedAt',clock_timestamp()),now())
  ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at;
  RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS capture_embedding_reindex_request ON settings;
CREATE TRIGGER capture_embedding_reindex_request AFTER INSERT OR UPDATE OF value ON settings
FOR EACH ROW EXECUTE FUNCTION capture_embedding_reindex_request();
`,
};
