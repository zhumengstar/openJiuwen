// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - PG Migration 034: Cleanup MiniMax Seed Providers
// =============================================================================
// 背景:迁移 003/007/025/010 seed 了 6 个 minimax-* provider,
// 但很多部署(尤其是本地 GPU 部署)不使用 minimax,apiKey 为空。
// 这些空 key provider 会被 getAlternateChatModel 误选为 fallback 目标,
// 导致 3 次 fetch 失败 → 任务 0steps 空答案。
//
// 本 migration:
//   1. 从 settings.providers 删除 id LIKE 'minimax%' 且 apiKey 为空的 seed provider
//      (保留用户配置了真实非空 apiKey 的 minimax provider — 不误删用户真实配置)
//   2. 从 settings.defaults 清除指向 minimax 的引用(设为空字符串)
//      (使用 jsonb_each 保留 boolean/number 等非字符串字段的原 JSONB 类型,
//       jsonb_each_text 会把 boolean false 转成 text "false",破坏 router.ts 比较)
//
// 特性:
//   - 幂等:若 minimax provider 已不存在,则 no-op
//   - 安全:仅在 EXISTS 待清理 minimax 引用时才 UPDATE,避免空写
//   - 保留非 minimax provider、非 minimax defaults、boolean/number defaults 不变
//   - 保留用户配置了真实 apiKey 的 minimax provider
// =============================================================================

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 34,
  name: 'cleanup_minimax_seed',

  sql: `
-- 1. 从 providers 数组删除 id LIKE 'minimax%' 且 apiKey 为空的 seed provider
--    保留用户配置了真实非空 apiKey 的 minimax provider (不误删用户真实配置)
--    WHERE 子句为"保留"过滤器: 保留 (a) 非 minimax provider, (b) 任意有非空 apiKey 的 provider
UPDATE settings
SET value = jsonb_set(
    value,
    '{providers}',
    COALESCE(
      (SELECT jsonb_agg(elem)
       FROM jsonb_array_elements(value->'providers') AS elem
       WHERE elem->>'id' NOT LIKE 'minimax%'
          OR (elem->>'apiKey' IS NOT NULL AND elem->>'apiKey' != '')),
      '[]'::jsonb
    ),
    updated_at = now()
  )
WHERE key = 'providers'
  AND value->'providers' IS NOT NULL
  AND EXISTS (
    SELECT 1 FROM jsonb_array_elements(value->'providers') AS elem
    WHERE elem->>'id' LIKE 'minimax%'
      AND (elem->>'apiKey' IS NULL OR elem->>'apiKey' = '')
  );

-- 2. 从 defaults 清除指向 minimax 的引用(设为空字符串)
--    用 jsonb_each (返回 JSONB value) 而非 jsonb_each_text (返回 text):
--      jsonb_each_text 会把 boolean/number 转成 text,破坏原类型
--      例如 allowProviderListFallback: false (boolean) → "false" (string),
--      router.ts 中 "false" !== false → true,会静默重新启用 fallback
--    #>> '{}' 提取标量 JSONB 的文本形式仅用于 LIKE 匹配;
--    ELSE 分支保留原始 JSONB value,确保 boolean/number 类型不丢失
--    EXISTS guard 仍用 jsonb_each_text 是安全的: boolean "false"/"true" 不会匹配 LIKE 'minimax%'
UPDATE settings
SET value = jsonb_set(
    value,
    '{defaults}',
    COALESCE(
      (SELECT jsonb_object_agg(dt.key,
         CASE WHEN (dt.value #>> '{}') LIKE 'minimax%' THEN '""'::jsonb ELSE dt.value END
       )
       FROM jsonb_each(value->'defaults') AS dt(key, value)),
      '{}'::jsonb
    ),
    updated_at = now()
  )
WHERE key = 'providers'
  AND value->'defaults' IS NOT NULL
  AND EXISTS (
    SELECT 1 FROM jsonb_each_text(value->'defaults') AS dt2(key, value)
    WHERE dt2.value LIKE 'minimax%'
  );
`,
};
