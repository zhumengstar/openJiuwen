import type { PGMigration } from '../pg';

/**
 * 040_agent_skill_package_dir
 *
 * Skill packages M1（#365b）：agent_skills 加可空 package_dir 列。
 * 值为 dataDir 相对路径（如 "skills/{skillId}"），NULL = 无附件的纯 prompt
 * 技能（全部存量），行为不变。上传/删除/列表 API 与 skill_invoke 的
 * workspacePath 注入都以此列存在性为准。
 */
export const migration: PGMigration = {
  version: 40,
  name: 'agent_skill_package_dir',
  sql: `
ALTER TABLE agent_skills
  ADD COLUMN IF NOT EXISTS package_dir TEXT DEFAULT NULL;
`,
};
