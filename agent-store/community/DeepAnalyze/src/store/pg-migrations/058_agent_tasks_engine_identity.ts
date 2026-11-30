import type { PGMigration } from '../pg';

// Version 49 is owned by sessions_kb_doc_state_snapshot in shared deployments.
// The migration runner records only the version, so identity mapping needs 58.
export const migration: PGMigration = {
  version: 58,
  name: 'agent_tasks_engine_identity',
  sql: `ALTER TABLE agent_tasks ADD COLUMN IF NOT EXISTS engine_task_id TEXT;`,
};
