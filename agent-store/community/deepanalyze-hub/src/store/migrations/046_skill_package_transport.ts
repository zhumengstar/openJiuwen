// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 046: marketplace_skills 加 skill 包传输列
 *
 * DA v1.0.5 的 Skill 包协议（M3）：worker 发布多文件 skill 时随
 * SkillSubmitRequest 附带 packageTarGzBase64（tar.gz 的 base64）与
 * packageFileCount。此前 Hub 的 submit 端点静默丢弃这两个字段 —— 发布
 * 成功但包不入库，安装侧退化为 prompt-only。本迁移补上持久化列：
 *   package_tar_gz      base64 字符串原样存储（TEXT，可含 ~43MB 文本）
 *   package_file_count  包内文件数
 * 旧数据保持 NULL（无包 skill，legacy 形态）。
 *
 * 配套：marketplace.ts 的 submit / submit-hub / download 端点。
 */

import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(`
    ALTER TABLE marketplace_skills
      ADD COLUMN IF NOT EXISTS package_tar_gz TEXT,
      ADD COLUMN IF NOT EXISTS package_file_count INT;
  `);
}

export async function down(query: QueryFn): Promise<void> {
  await query(`
    ALTER TABLE marketplace_skills
      DROP COLUMN IF EXISTS package_file_count,
      DROP COLUMN IF EXISTS package_tar_gz;
  `);
}
