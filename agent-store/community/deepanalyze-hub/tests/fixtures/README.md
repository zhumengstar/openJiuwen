# Test Fixtures

SQL/JSON fixtures for tests that need pre-seeded DB state.

## Files

| File | Purpose | Loaded by |
|------|---------|-----------|
| `seed-backups.sql` | 8 worker_backups rows covering all 6 statuses | A1.5 backup cleanup tests |
| `seed-modules.json` | 7 module_states rows for DA module tests | B3/B4 tests |

## Conventions

- All fixture IDs use `seed-test-*` prefix for traceable cleanup.
- Idempotent: `DELETE WHERE id LIKE 'seed-test-%'` before INSERT.
- Wrapped in `BEGIN; ... COMMIT;` (SQL files).
- NEVER run against production DB — guarded by `NODE_ENV` check at caller side.

## Usage

From tests:

```typescript
import { readFileSync } from "node:fs";
import { sqlExec } from "../e2e/fixtures";

beforeEach(async () => {
  // Ensure worker exists first (foreign key). Column names match
  // migration 007: organization_id (not org_id), user_id (not owner_id).
  // registered_at replaces created_at.
  await sqlExec(`
    INSERT INTO workers (id, name, display_name, hostname, endpoint, version,
                         capabilities, status, worker_token, registered_at,
                         approved_at, approved_by, user_id, organization_id,
                         protocol_version, applied_at)
    VALUES ('seed-test-wk-01', 'Seed Test Worker', 'Seed Test Worker',
            'test.local', 'http://test:21000', '0.0.0',
            '{}', 'online', 'seed-test-token', NOW(),
            NOW(), 'u_admin', 'u_admin', 'org_dsi',
            1, NOW())
    ON CONFLICT (id) DO NOTHING
  `);
  // Then load backups
  const sql = readFileSync("tests/fixtures/seed-backups.sql", "utf8");
  await sqlExec(sql);
});

afterEach(async () => {
  await sqlExec(`DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%'`);
  await sqlExec(`DELETE FROM workers WHERE id = 'seed-test-wk-01'`);
});
```

## seed-modules.json Schema

Each row represents a DA module state. Used by B3 (probe) and B4 (lifecycle) tests via:

```typescript
import modules from "../../tests/fixtures/seed-modules.json";
// Mock the DA /api/modules endpoint to return this shape
```

Fields: `moduleId`, `displayName`, `category` (llm/asr/ocr/parsing/vlm), `state`
(not_installed/installing/installed/error), `probeType` (matches B3.2 list),
`lastProbeAt`, `lastProbeHealthy`, optional `endpoint`/`version`/`errorMessage`.
