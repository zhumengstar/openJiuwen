import type { PGMigration } from '../pg';

/**
 * 037_kb_preprocess_status
 *
 * 深度预处理增强：持久化预处理成功/失败状态。
 *
 * 背景：`.then()` 回调无条件把 `last_preprocessed_at` 设为当前时间，即使 LLM
 * provider 401、API Key 无效、Agent 中途崩溃等情况下前端仍然显示绿色「预处理完成」。
 * 本 migration 增加两个字段：
 *   - last_preprocess_status: 'success' | 'failed' | NULL
 *   - last_preprocess_error: 失败原因文本（截断 500 字），成功时为 NULL
 *
 * 前端据此显示成功 toast / 失败横幅，并保留状态跨刷新。
 */
export const migration: PGMigration = {
  version: 37,
  name: 'kb_preprocess_status',
  sql: `
ALTER TABLE knowledge_bases
  ADD COLUMN IF NOT EXISTS last_preprocessed_at TIMESTAMPTZ DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS last_preprocess_status TEXT DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS last_preprocess_error TEXT DEFAULT NULL;
`,
};
