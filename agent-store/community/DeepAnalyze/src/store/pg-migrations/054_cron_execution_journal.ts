import type { PGMigration } from "../pg";

/** TS-owned execution/result journal. Platform occurrences have their own bootstrap. */
export const migration: PGMigration = {
  version: 54,
  name: "cron_execution_journal",
  sql: [
    "CREATE TABLE IF NOT EXISTS cron_execution_journal (" +
      "occurrence_id text PRIMARY KEY, job_id text NOT NULL, tenant_id text NOT NULL, " +
      "claim_token text NOT NULL, claim_expires_at timestamptz NOT NULL, job jsonb NOT NULL, " +
      "stage text NOT NULL DEFAULT 'prepared',session_id text, task_id text,engine_task_id text, " +
      "result jsonb, report_state text NOT NULL DEFAULT 'pending', last_error text, " +
      "deferred_history jsonb NOT NULL DEFAULT '[]'::jsonb, " +
      "worker_token text,worker_until timestamptz, created_at timestamptz NOT NULL DEFAULT now(),updated_at timestamptz NOT NULL DEFAULT now())",
    "CREATE INDEX IF NOT EXISTS cron_execution_pending ON cron_execution_journal(tenant_id,report_state,worker_until)",
  ].join(";\n"),
};
