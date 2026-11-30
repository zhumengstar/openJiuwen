import type { PGMigration } from '../pg';

/**
 * 041_documents_file_size_bigint
 *
 * SEC-003 M3（Task 5 / SEC-007）：documents.file_size 从 INTEGER 升 BIGINT。
 * INTEGER 上限约 2.1GB，2048MB 的默认文档上传帽（DA_UPLOAD_MAX_DOC_MB）
 * 会让合法上传在写库时溢出。存量值全部 < 2GB，无需回填。
 */
export const migration: PGMigration = {
  version: 41,
  name: 'documents_file_size_bigint',
  sql: `
ALTER TABLE documents ALTER COLUMN file_size TYPE BIGINT;
`,
};
