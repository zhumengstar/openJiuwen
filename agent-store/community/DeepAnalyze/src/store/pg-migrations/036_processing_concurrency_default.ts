import type { PGMigration } from '../pg';

/**
 * 036_processing_concurrency_default
 *
 * Issue #289: processing_concurrency was seeded as '1' in 001_init, causing
 * only 1 document to be processed at a time. With 245 documents this creates
 * a massive bottleneck (157/245 stuck after 1+ hour).
 *
 * Bump default to 3 (a conservative middle ground — #289 suggested 3-5).
 * Existing deployments that explicitly set processing_concurrency=1 will be
 * upgraded to 3, since 1 was the seeded default and most users haven't
 * intentionally chosen it. Deployments that set it to other values (2+)
 * keep their choice.
 *
 * The ProcessingQueue constructor default is already 5, but the DB seed
 * overrides it. This migration aligns the DB default with a reasonable
 * production value.
 */
export const migration: PGMigration = {
  version: 36,
  name: 'processing_concurrency_default',
  sql: `
-- Bump processing_concurrency from 1 to 3 for existing deployments.
-- Only update if current value is 1 (the original seeded default).
-- Deployments that set it to other values keep their choice.
UPDATE settings
SET value = '3'::jsonb
WHERE key = 'processing_concurrency'
  AND value::text = '1';

-- Ensure the setting exists for fresh installs (default 3).
INSERT INTO settings (key, value)
VALUES ('processing_concurrency', '3'::jsonb)
ON CONFLICT (key) DO NOTHING;
`,
};
