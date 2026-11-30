// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 008: seed admin 用户
 * 密码从 ADMIN_PASSWORD 环境变量读取；未设置时随机生成并打印到控制台。
 */

import type { QueryResultRow } from "pg";
import bcrypt from "bcryptjs";
import { randomBytes } from "crypto";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  const existing = await query(`SELECT id FROM users WHERE username = 'admin'`);
  if (existing.rows.length > 0) {
    await query(`UPDATE users SET is_super_admin = TRUE WHERE username = 'admin'`);
    await query(`
      INSERT INTO user_roles (user_id, role_id)
      SELECT 'admin', 'role_super_admin'
      WHERE EXISTS (SELECT 1 FROM users WHERE username = 'admin')
      ON CONFLICT DO NOTHING
    `);
    return;
  }

  const adminPassword = process.env.ADMIN_PASSWORD || randomBytes(12).toString("hex");
  if (!process.env.ADMIN_PASSWORD) {
    console.info("========================================");
    console.info("  Admin account created with random password:");
    console.info(`  Username: admin`);
    console.info(`  Password: ${adminPassword}`);
    console.info("  Please change it immediately after login.");
    console.info("  (Set ADMIN_PASSWORD env to use a custom password)");
    console.info("========================================");
  }

  const passwordHash = await bcrypt.hash(adminPassword, 10);
  await query(
    `INSERT INTO users (id, username, display_name, password_hash, auth_source, is_super_admin, role)
     VALUES ('admin', 'admin', 'Super Admin', $1, 'local', TRUE, 'admin')`,
    [passwordHash],
  );

  await query(
    `INSERT INTO user_roles (user_id, role_id) VALUES ('admin', 'role_super_admin') ON CONFLICT DO NOTHING`,
  );
}

export async function down(query: QueryFn): Promise<void> {
  await query(`DELETE FROM user_roles WHERE user_id = 'admin'`);
  await query(`DELETE FROM users WHERE username = 'admin'`);
}
