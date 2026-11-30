// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeEach } from "bun:test";
import { query } from "../../src/store/pg";
import {
  generatePgCredentials,
  savePgCredentials,
  loadPgCredentials,
  ensurePgCredentials,
} from "../../src/domain/worker-pg-credentials";
import { encryptString } from "../../src/core/crypto";

// 用 fixture worker ID，前后清理
const TEST_WORKER_ID = "test-pg-cred-worker";

beforeEach(async () => {
  // 确保 fixture worker 存在（用 ON CONFLICT DO NOTHING）
  await query(
    `INSERT INTO workers (id, hostname, worker_token, status)
     VALUES ($1, 'test-host', 'test-token-pg-cred', 'pending')
     ON CONFLICT (id) DO NOTHING`,
    [TEST_WORKER_ID],
  );
  // 清空 PG 凭据字段
  await query(`UPDATE workers SET pg_password_encrypted = NULL WHERE id = $1`, [TEST_WORKER_ID]);
});

describe("generatePgCredentials", () => {
  test("返回默认 database / username + 32 字节随机密码", async () => {
    const c = await generatePgCredentials();
    expect(c.database).toBe("deepanalyze");
    expect(c.username).toBe("da");
    expect(c.password.length).toBeGreaterThanOrEqual(32);
    // base64 编码后是 ASCII
    expect(/^[A-Za-z0-9+/=]+$/.test(c.password)).toBe(true);
  });

  test("两次生成密码不同", async () => {
    const a = await generatePgCredentials();
    const b = await generatePgCredentials();
    expect(a.password).not.toBe(b.password);
  });
});

describe("savePgCredentials + loadPgCredentials", () => {
  test("save 后 load 返回相同明文（加密往返）", async () => {
    const creds = await generatePgCredentials();
    await savePgCredentials(TEST_WORKER_ID, creds);

    const loaded = await loadPgCredentials(TEST_WORKER_ID);
    expect(loaded.password).toBe(creds.password);
    expect(loaded.username).toBe(creds.username);
    expect(loaded.database).toBe(creds.database);
  });

  test("DB 存的是密文不是明文", async () => {
    const creds = await generatePgCredentials();
    await savePgCredentials(TEST_WORKER_ID, creds);

    const { rows } = await query<{ pg_password_encrypted: string | null }>(
      `SELECT pg_password_encrypted FROM workers WHERE id = $1`,
      [TEST_WORKER_ID],
    );
    expect(rows[0].pg_password_encrypted).not.toBeNull();
    expect(rows[0].pg_password_encrypted).not.toContain(creds.password);
  });
});

describe("ensurePgCredentials", () => {
  test("无凭据时生成 + 入库", async () => {
    const c = await ensurePgCredentials(TEST_WORKER_ID);
    expect(c.password.length).toBeGreaterThanOrEqual(32);

    const again = await ensurePgCredentials(TEST_WORKER_ID);
    expect(again.password).toBe(c.password);  // 幂等
  });

  test("有凭据时不重新生成（幂等）", async () => {
    const first = await ensurePgCredentials(TEST_WORKER_ID);
    const second = await ensurePgCredentials(TEST_WORKER_ID);
    expect(second.password).toBe(first.password);
  });

  test("loadPgCredentials 抛错当 pg_database/username 为空字符串（#5 defense-in-depth）", async () => {
    // 模拟脏数据 — DB NOT NULL 约束允许空字符串，但 load 应显式拒绝
    await query(
      `UPDATE workers SET pg_database = '', pg_username = '', pg_password_encrypted = $2 WHERE id = $1`,
      [TEST_WORKER_ID, encryptString("test-pw")],
    );
    await expect(loadPgCredentials(TEST_WORKER_ID)).rejects.toThrow(/incomplete pg credentials/i);

    // 清理：恢复默认值供后续测试
    await query(
      `UPDATE workers SET pg_database = 'deepanalyze', pg_username = 'da' WHERE id = $1`,
      [TEST_WORKER_ID],
    );
  });
});

// ─── §A2.4: worker-not-found + corrupt ciphertext ───────────────────────

describe("loadPgCredentials error paths (§A2.4)", () => {
  test("worker 不存在 → 抛 'worker not found'", async () => {
    // 用一个不可能存在的 worker ID
    const nonexistentId = "test-nonexistent-worker-9999";
    // 确保该 worker 不存在
    await query(`DELETE FROM workers WHERE id = $1`, [nonexistentId]);

    await expect(loadPgCredentials(nonexistentId)).rejects.toThrow(/worker.*not found/i);

    // ensurePgCredentials 也应抛（错误不匹配 "no pg_password_encrypted"，不会 fallback 到生成）
    await expect(ensurePgCredentials(nonexistentId)).rejects.toThrow(/worker.*not found/i);
  });

  test("密文损坏 → 解密失败抛错", async () => {
    // 插入一条密文损坏的记录 — 不是有效的 AES-GCM 密文
    const corruptWorkerId = "test-corrupt-cred-worker";
    await query(
      `INSERT INTO workers (id, hostname, worker_token, status, pg_database, pg_username, pg_password_encrypted)
       VALUES ($1, 'corrupt-host', 'corrupt-token', 'pending', 'deepanalyze', 'da', 'not-valid-base64-ciphertext')
       ON CONFLICT (id) DO UPDATE SET
         pg_database = 'deepanalyze',
         pg_username = 'da',
         pg_password_encrypted = 'not-valid-base64-ciphertext'`,
      [corruptWorkerId],
    );

    // decryptString 对损坏的密文会抛 AES-GCM auth tag 验证失败错误
    await expect(loadPgCredentials(corruptWorkerId)).rejects.toThrow();

    // ensurePgCredentials 也应抛（解密错误不匹配 "no pg_password_encrypted"）
    await expect(ensurePgCredentials(corruptWorkerId)).rejects.toThrow();

    // 清理
    await query(`DELETE FROM workers WHERE id = $1`, [corruptWorkerId]);
  });
});
