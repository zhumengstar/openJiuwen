// Explicit one-shot migration. Does not import the application or start workers.
import { initDatabase } from './migrate.js';
import { closePool, getPool } from './pg.js';
import { verifyRemoteSchema } from './schema-fence.js';
try {
  if (process.argv.includes('--verify-only')) { process.env.DA_SCHEMA_MODE = 'verify'; await getPool(); }
  else { await initDatabase(); }
  await verifyRemoteSchema();
} catch (error) {
  console.error('[migration] schema verification failed', error instanceof Error ? error.message : 'unknown');
  process.exitCode = 1;
} finally { await closePool(); }
