import { describe, expect, it } from 'vitest';
import { REMOTE_SCHEMA_SQL } from '../schema-fence.js';

describe('remote schema fence', () => {
  it('accepts migrations newer than 057', () => {
    expect(REMOTE_SCHEMA_SQL).toContain('(SELECT max(version) FROM _pg_migrations)>=57');
    expect(REMOTE_SCHEMA_SQL).not.toContain('(SELECT max(version) FROM _pg_migrations)=57');
  });
});
