import { getPool } from './pg.js';
/** Read-only catalog validation; never repairs or installs schema. */
export const DELETION_FENCE_SQL = `
                SELECT EXISTS(SELECT 1 FROM _pg_migrations WHERE version=55)
                  AND NOT EXISTS (
                    SELECT 1 FROM (VALUES
                      ('sessions','session_write_fence'),('messages','session_write_fence'),
                      ('agent_tasks','session_write_fence'),('workflows','session_write_fence'),
                      ('session_memory','session_write_fence'),('reports','session_write_fence'),
                      ('workflow_logs','session_child_write_fence'),('report_references','session_child_write_fence'),
                      ('agent_todos','session_child_write_fence'),('sessions','session_delete_fence'),
                      ('agent_todos','session_todo_delete_disambiguation')) required(relation,name)
                    WHERE NOT EXISTS(SELECT 1 FROM pg_trigger t
                      WHERE t.tgrelid=to_regclass(required.relation) AND t.tgname=required.name
                        AND NOT t.tgisinternal AND t.tgenabled IN ('O','A')))
                  AND NOT EXISTS(SELECT 1 FROM (VALUES ('session_deletion_tombstones'),
                    ('session_write_serializers'),('session_todo_bindings'),('session_child_bindings')) required(name)
                    WHERE NOT EXISTS(SELECT 1 FROM pg_class c WHERE c.oid=to_regclass(required.name)
                      AND c.relrowsecurity AND c.relforcerowsecurity))
                `;
export const REMOTE_SCHEMA_SQL = `
 SELECT (SELECT max(version) FROM _pg_migrations)>=57
   AND (SELECT count(*) FROM _pg_migrations WHERE version IN (53,54,55,56,57))=5
   AND EXISTS(SELECT 1 FROM pg_class WHERE oid=to_regclass('remote_task_recovery') AND relrowsecurity AND relforcerowsecurity)
 AND NOT EXISTS(SELECT 1 FROM (VALUES
 ('task_id','text',true),('tenant_id','text',true),('session_id','text',false),('reason','text',true),
 ('attempts','integer',true),('next_attempt_at','timestamp with time zone',true),
 ('lease_owner','text',false),('lease_until','timestamp with time zone',false),('updated_at','timestamp with time zone',true)
 ) required(name,type,nonnull) WHERE NOT EXISTS(SELECT 1 FROM pg_attribute a
 WHERE a.attrelid=to_regclass('remote_task_recovery') AND a.attname=required.name AND a.attnum>0
 AND NOT a.attisdropped AND format_type(a.atttypid,a.atttypmod)=required.type AND a.attnotnull=required.nonnull))
 AND NOT EXISTS(SELECT 1 FROM (VALUES ('task_id','agent_tasks'),('session_id','sessions')) required(col,relation)
 WHERE NOT EXISTS(SELECT 1 FROM pg_constraint c WHERE c.conrelid=to_regclass('remote_task_recovery')
 AND c.contype='f' AND c.convalidated AND c.confdeltype='c' AND c.confrelid=to_regclass(required.relation)
 AND c.conkey=ARRAY[(SELECT attnum FROM pg_attribute WHERE attrelid=c.conrelid AND attname=required.col)]::smallint[]
 AND c.confkey=ARRAY[(SELECT attnum FROM pg_attribute WHERE attrelid=c.confrelid AND attname='id')]::smallint[]))
 AND (SELECT count(*) FROM pg_policy WHERE polrelid=to_regclass('remote_task_recovery'))=1
 AND EXISTS(SELECT 1 FROM pg_policy p WHERE p.polrelid=to_regclass('remote_task_recovery')
 AND p.polname='recovery_scope' AND p.polcmd='*' AND p.polpermissive AND p.polroles=ARRAY[0]::oid[]
 AND pg_get_expr(p.polqual,p.polrelid) = $policy$((tenant_id = current_setting('app.current_org'::text, true)) OR (current_setting('app.current_org'::text, true) = '*'::text))$policy$
 AND pg_get_expr(p.polwithcheck,p.polrelid) = pg_get_expr(p.polqual,p.polrelid))
   AND to_regclass('skill_sync_state') IS NOT NULL
   AND NOT EXISTS(SELECT 1 FROM (VALUES ('occurrence_id'),('tenant_id'),('stage'),
     ('report_state'),('claim_token'),('worker_token'),('deferred_history'),('result')) required(name)
     WHERE NOT EXISTS(SELECT 1 FROM pg_attribute a WHERE a.attrelid=to_regclass('cron_execution_journal')
       AND a.attname=required.name AND a.attnum>0 AND NOT a.attisdropped))
   AND EXISTS(SELECT 1 FROM pg_trigger t WHERE t.tgrelid=to_regclass('agent_skills')
     AND t.tgname='agent_skills_sync' AND t.tgfoid=to_regprocedure('capture_skill_sync()')
     AND NOT t.tgisinternal AND t.tgenabled IN ('O','A'))
   AND EXISTS(SELECT 1 FROM pg_trigger t WHERE t.tgrelid=to_regclass('settings')
     AND t.tgname='capture_embedding_reindex_request' AND t.tgfoid=to_regprocedure('capture_embedding_reindex_request()')
     AND NOT t.tgisinternal AND t.tgenabled IN ('O','A'))
`;
export async function verifyRemoteSchema(): Promise<void> {
  const pool = await getPool();
  const result = await pool.query<{ ready: boolean }>('SELECT (' + DELETION_FENCE_SQL + ') AS ready');
  if (result.rows[0]?.ready !== true) { throw new Error('Migration 055 deletion fence is missing or disabled'); }
  const contract = await pool.query<{ ready: boolean }>('SELECT (' + REMOTE_SCHEMA_SQL + ') AS ready');
  if (contract.rows[0]?.ready !== true) { throw new Error('Remote schema 057 contract is missing, disabled or incompatible'); }
}
