-- Seed worker_backups rows for backup cleanup tests (A1.5) and backup
-- lifecycle tests (A1.1-A1.7).
--
-- Idempotent: deletes seed-test-* rows first, then inserts.
-- Requires: a worker with id='seed-test-wk-01' to exist (created by the
-- test itself or by another fixture). We use ON DELETE CASCADE so cleanup
-- is automatic when the worker is deleted.
--
-- Run with:
--   psql -h localhost -U deepanalyze -d deepanalyze_hub -f tests/fixtures/seed-backups.sql
-- Or from tests:
--   await sqlExec(readFileSync('tests/fixtures/seed-backups.sql', 'utf8'));

BEGIN;

-- Cleanup previous seed
DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%';

-- Insert 8 rows covering all 6 statuses
INSERT INTO worker_backups (
  id, worker_id, backup_type, from_tag, to_tag,
  pg_dump_path, data_archive_path, manifest_path, size_bytes, pg_version,
  status, created_by, expires_at
) VALUES
  -- 1. verified (newest, not expired)
  ('seed-test-bk-01', 'seed-test-wk-01', 'pre_upgrade', '0.7.6', '0.7.7',
   '/data/backups/seed-test-bk-01.dump', '/data/backups/seed-test-bk-01.tar.gz',
   '/data/backups/seed-test-bk-01/manifest.json', 1048576, '16.4',
   'verified', 'system', NOW() + INTERVAL '25 days'),

  -- 2. verified but EXPIRED (cleanup target)
  ('seed-test-bk-02', 'seed-test-wk-01', 'pre_upgrade', '0.7.5', '0.7.6',
   '/data/backups/seed-test-bk-02.dump', NULL,
   '/data/backups/seed-test-bk-02/manifest.json', 524288, '16.4',
   'verified', 'system', NOW() - INTERVAL '5 days'),

  -- 3. failed (cleanup target)
  ('seed-test-bk-03', 'seed-test-wk-01', 'manual', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'failed', 'system', NOW() - INTERVAL '2 days'),

  -- 4. failed EXPIRED (cleanup target)
  ('seed-test-bk-04', 'seed-test-wk-01', 'scheduled', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'failed', 'system', NOW() - INTERVAL '40 days'),

  -- 5. deletion_failed (retry target)
  ('seed-test-bk-05', 'seed-test-wk-01', 'pre_upgrade', '0.7.4', '0.7.5',
   '/data/backups/seed-test-bk-05.dump', '/data/backups/seed-test-bk-05.tar.gz',
   '/data/backups/seed-test-bk-05/manifest.json', 2097152, '16.3',
   'deletion_failed', 'system', NOW() - INTERVAL '10 days'),

  -- 6. expired (already-cleaned row, no files)
  ('seed-test-bk-06', 'seed-test-wk-01', 'pre_upgrade', '0.7.3', '0.7.4',
   NULL, NULL, NULL, NULL, NULL,
   'expired', 'system', NOW() - INTERVAL '15 days'),

  -- 7. created (in-progress, NOT a cleanup target even if expires_at passed)
  ('seed-test-bk-07', 'seed-test-wk-01', 'manual', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'created', 'system', NOW() + INTERVAL '30 days'),

  -- 8. restored (kept for audit, NOT a cleanup target)
  ('seed-test-bk-08', 'seed-test-wk-01', 'pre_upgrade', '0.7.2', '0.7.3',
   '/data/backups/seed-test-bk-08.dump', NULL,
   '/data/backups/seed-test-bk-08/manifest.json', 1572864, '16.2',
   'restored', 'system', NOW() - INTERVAL '60 days');

COMMIT;

-- Verification (run separately):
-- SELECT id, status, expires_at < NOW() AS expired FROM worker_backups
--   WHERE id LIKE 'seed-test-bk-%' ORDER BY id;
