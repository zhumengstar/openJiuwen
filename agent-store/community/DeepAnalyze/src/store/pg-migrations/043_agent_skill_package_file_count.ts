import type { PGMigration } from '../pg';

/**
 * 043_agent_skill_package_file_count
 *
 * Skill packages M3（Task 3）：agent_skills 加可空 package_file_count 列。
 * 由上传/删除端点在落盘成功后维护（+N / -1）；NULL = 未持久化（全部存量行），
 * 读侧 packageFileCountOf 以列值优先、NULL 走 walkPackageFiles 兜底，行为不变。
 */
export const migration: PGMigration = {
  version: 43,
  name: 'agent_skill_package_file_count',
  sql: `
ALTER TABLE agent_skills ADD COLUMN IF NOT EXISTS package_file_count INTEGER DEFAULT NULL;
`,
};
