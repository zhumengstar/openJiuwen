import { describe, expect, it, vi } from 'vitest';
import { migration as sharedMigration } from '../../../../store/pg-migrations/049_sessions_kb_doc_state_snapshot.js';
import { migration } from '../../../../store/pg-migrations/058_agent_tasks_engine_identity.js';

const mock = vi.hoisted(() => {
  const query = vi.fn(async (sql: string) => ({rows: sql === 'SELECT version FROM _pg_migrations' ? [45,46,47,48,49,50,51,52,53,54,55,56,57].map(version=>({version})) : []}));
  const client = {query, release:vi.fn()};
  return {query, client};
});
vi.mock('pg', () => ({default:{Pool:class {
  query = mock.query;
  on() {}
  async connect() {return mock.client;}
}}}));
import { migratePG } from '../../../../store/pg.js';

describe('shared deployment task identity migration', () => {
  it('applies identity mapping when the shared database already owns version 49', async () => {
    await migratePG([sharedMigration, migration]);
    expect(mock.query).not.toHaveBeenCalledWith(sharedMigration.sql);
    expect(mock.query).toHaveBeenCalledWith(migration.sql);
    expect(mock.query).toHaveBeenCalledWith('INSERT INTO _pg_migrations (version, name) VALUES ($1, $2)',[58,'agent_tasks_engine_identity']);
  });
});
