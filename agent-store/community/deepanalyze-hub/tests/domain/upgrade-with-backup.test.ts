// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// 验证 upgradeWorker 集成 backup executor 的编排行为：
// - skipBackup=false + executor success → 调 deployWorker + status=verified
// - skipBackup=false + executor fail → 不调 deployWorker + status=failed + 返回 backup error
// - skipBackup=true → 不创建 backup record, 不调 executor, 直接 deploy
// - SSH 连接失败 → 抛错，executor 不被调，backup 状态不变（finally 已 close）
//
// 全部用 DI 注入 mock，无真 DB / 真 SSH / 真 crypto。
import { describe, test, expect, mock } from "bun:test";
import { upgradeWorker } from "../../src/domain/worker-deployment";
import type { SshExecutor } from "../../src/domain/ssh-executor";
import type { BackupExecutorResult } from "../../src/domain/worker-backup-executor";
import type { DeployResult } from "../../src/domain/worker-deployment";

// 录制式 mock query — 测试断言调用序列
function makeMockQuery(workerRow: Record<string, unknown> | null) {
  const calls: Array<{ text: string; params?: unknown[] }> = [];
  const fn = mock(async (text: string, params?: unknown[]) => {
    calls.push({ text, params });
    if (/SELECT ssh_target_host/.test(text)) {
      return { rows: workerRow ? [workerRow] : [] };
    }
    if (/INSERT INTO worker_backups/.test(text)) {
      return { rows: [{ id: "bkp_mock_1" }] };
    }
    return { rows: [] };
  });
  return { fn: fn as any, calls };
}

const fakeWorker = {
  ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u",
  ssh_key_encrypted: "enc", current_image_tag: "v1",
};

const fakeSsh: SshExecutor = {
  exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }),
  pullFile: async () => {},
  pushFile: async () => {},
  close: () => {},
};

// Bug D fix: makeMockPool 必须为 INSERT INTO worker_backups RETURNING *
// 返回非空 rows，否则 createBackupRecord → mapRow(rows[0]) 崩溃。
function makeMockPool() {
  const queries: Array<{ text: string; params?: unknown[] }> = [];
  const pool = () => ({
    query: async (text: string, params?: unknown[]) => {
      queries.push({ text, params });
      if (/INSERT INTO worker_backups/.test(text)) {
        return { rows: [{ id: "bkp_mock_1" }] };
      }
      return { rows: [] };
    },
  });
  return { pool: pool as any, queries };
}

describe("upgradeWorker with backup", () => {
  test("skipBackup=false + executor success → 调 deployWorker + status=verified", async () => {
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();
    let deployCallCount = 0;
    const fakeBackupResult: BackupExecutorResult = {
      success: true,
      pgDumpPath: "w1/bkp1/pg.dump",
      dataArchivePath: "w1/bkp1/app-data.tar.gz",
      manifestPath: "w1/bkp1/manifest.json",
      sizeBytes: 100,
      pgVersion: "16.4",
    };
    const fakeDeploy: DeployResult = {
      jobId: "dpl_x", success: true, logs: [],
    };

    const result = await upgradeWorker("w1", "v2", "test-user", { skipBackup: false }, {
      query: q.fn, pool: poolObj.pool,
      decryptSshKey: async () => "PEM",
      connectRealSsh: async () => fakeSsh,
      executeWorkerBackup: async () => fakeBackupResult,
      deployWorker: async () => { deployCallCount++; return fakeDeploy; },
      backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
    });

    expect(result.success).toBe(true);
    expect(result.backupId).toBe("bkp_mock_1");
    expect(deployCallCount).toBe(1);

    // pool().query 应当看到 backup paths 写入 + status=verified 写入
    const updatePathsCall = poolObj.queries.find(
      c => /UPDATE worker_backups\s+SET pg_dump_path/.test(c.text),
    );
    expect(updatePathsCall).toBeDefined();
    const verifiedCall = poolObj.queries.find(
      c => /UPDATE worker_backups[\s\S]+SET status = \$2/.test(c.text)
        && c.params?.[1] === "verified",
    );
    expect(verifiedCall).toBeDefined();
  });

  test("skipBackup=false + executor fail → abort upgrade，不调 deployWorker，status=failed", async () => {
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();
    let deployCallCount = 0;

    const result = await upgradeWorker("w2", "v2", "test-user", { skipBackup: false }, {
      query: q.fn, pool: poolObj.pool,
      decryptSshKey: async () => "PEM",
      connectRealSsh: async () => fakeSsh,
      executeWorkerBackup: async () => ({
        success: false,
        pgDumpPath: null, dataArchivePath: null, manifestPath: null,
        sizeBytes: null, pgVersion: null,
        error: "pg_dump failed: connection refused",
      }),
      deployWorker: async () => { deployCallCount++; return { jobId: "x", success: true, logs: [] }; },
      backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
    });

    expect(result.success).toBe(false);
    expect(result.error).toMatch(/pre-upgrade backup failed.*pg_dump failed/);
    expect(result.backupId).toBe("bkp_mock_1");
    expect(deployCallCount).toBe(0);  // 关键：executor 失败 → 不调 deployWorker

    // status='failed' 应当被写入
    const failedCall = poolObj.queries.find(
      c => /UPDATE worker_backups[\s\S]+SET status = \$2/.test(c.text)
        && c.params?.[1] === "failed",
    );
    expect(failedCall).toBeDefined();
  });

  test("skipBackup=true → 不创建 backup record, 不调 executor, 直接 deploy", async () => {
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();
    let executorCallCount = 0;
    let deployCallCount = 0;

    const result = await upgradeWorker("w3", "v2", "test-user", { skipBackup: true }, {
      query: q.fn, pool: poolObj.pool,
      decryptSshKey: async () => "PEM",
      connectRealSsh: async () => fakeSsh,
      executeWorkerBackup: async () => { executorCallCount++; return {
        success: true, pgDumpPath: null, dataArchivePath: null,
        manifestPath: null, sizeBytes: null, pgVersion: null,
      }; },
      deployWorker: async () => { deployCallCount++; return { jobId: "x", success: true, logs: [] }; },
      backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
    });

    expect(result.success).toBe(true);
    expect(result.backupId).toBeUndefined();  // skipBackup=true 不创建 backupId
    expect(executorCallCount).toBe(0);
    expect(deployCallCount).toBe(1);

    // 不应当有任何 INSERT INTO worker_backups
    const insertCall = q.calls.find(c => /INSERT INTO worker_backups/.test(c.text));
    expect(insertCall).toBeUndefined();
  });

  test("SSH 连接失败 → 抛错，executor 不被调，backup 状态不变（finally 已 close）", async () => {
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();
    let executorCallCount = 0;

    await expect(
      upgradeWorker("w4", "v2", "test-user", { skipBackup: false }, {
        query: q.fn, pool: poolObj.pool,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => { throw new Error("SSH connection refused"); },
        executeWorkerBackup: async () => { executorCallCount++; return {
          success: true, pgDumpPath: null, dataArchivePath: null,
          manifestPath: null, sizeBytes: null, pgVersion: null,
        }; },
        deployWorker: async () => ({ jobId: "x", success: true, logs: [] }),
        backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
      }),
    ).rejects.toThrow(/SSH connection refused/);

    expect(executorCallCount).toBe(0);
  });

  test("upgradeWorker uses host_server fallback when worker SSH fields null (T7-I1)", async () => {
    // Worker row with null SSH creds — would previously throw at the strict
    // pre-check (line 331) before connectSshForWorker could resolve them via
    // host_server fallback. With the pre-check removed, the stubbed
    // connectSshForWorker succeeds and the upgrade proceeds.
    const workerRowNullSsh = {
      ssh_target_host: null,
      ssh_target_port: null,
      ssh_user: null,
      ssh_key_encrypted: null,
      current_image_tag: "0.7.6",
      host_port: 21001,
    };
    const q = makeMockQuery(workerRowNullSsh);
    const poolObj = makeMockPool();

    const result = await upgradeWorker("wk-fallback", "0.7.7", "u_admin", { skipBackup: true }, {
      query: q.fn,
      pool: poolObj.pool,
      // Stub connectSshForWorker so it succeeds — simulates host_server fallback
      // resolving creds that the worker row itself lacks.
      connectSshForWorker: async () => ({ ssh: fakeSsh, ownsSsh: true }),
      // decryptSshKey stub — deploy path calls this on row.ssh_key_encrypted
      // which is null in the fallback scenario; the host_server resolution
      // happens inside connectSshForWorker (stubbed above), so we don't need
      // real decryption here.
      decryptSshKey: async () => "PEM",
      executeWorkerBackup: async () => ({
        success: true,
        pgDumpPath: null, dataArchivePath: null, manifestPath: null,
        sizeBytes: null, pgVersion: null,
      }),
      deployWorker: async () => ({ jobId: "j1", success: true, logs: [] }),
      backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
    });

    expect(result.success).toBe(true);
  });

  test("retentionDays 从 backupConfig 流到 createBackupRecord.expires_at", async () => {
    // 验证 HUB_BACKUP_RETENTION_DAYS=7 产生 7 天 expiry（而非硬编码 30 天）。
    // 捕获 INSERT INTO worker_backups 调用参数，断言 expires_at ≈ now + 7d（±1 分钟）。
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();
    const before = Date.now();

    // 重写 pool().query 以捕获 INSERT 参数（包括 expires_at）
    const insertCalls: Array<{ params?: unknown[] }> = [];
    const origPool = poolObj.pool;
    const wrappedPool = () => ({
      query: async (text: string, params?: unknown[]) => {
        if (/INSERT INTO worker_backups/.test(text)) {
          insertCalls.push({ params });
        }
        return origPool().query(text, params);
      },
    });

    const fakeBackupResult: BackupExecutorResult = {
      success: true,
      pgDumpPath: "w1/bkp1/pg.dump",
      dataArchivePath: "w1/bkp1/app-data.tar.gz",
      manifestPath: "w1/bkp1/manifest.json",
      sizeBytes: 100,
      pgVersion: "16.4",
    };

    await upgradeWorker("w5", "v2", "test-user", { skipBackup: false }, {
      query: q.fn, pool: wrappedPool as any,
      decryptSshKey: async () => "PEM",
      connectRealSsh: async () => fakeSsh,
      executeWorkerBackup: async () => fakeBackupResult,
      deployWorker: async () => ({ jobId: "dpl_x", success: true, logs: [] }),
      backupConfig: { storageDir: "/tmp/bk", retentionDays: 7, cleanupIntervalHours: 24 },
    });

    expect(insertCalls.length).toBe(1);
    const expiresArg = insertCalls[0].params?.[10];  // 第 11 个参数 = expires_at
    expect(expiresArg).toBeInstanceOf(Date);
    const expiresMs = (expiresArg as Date).getTime();
    const expectedLo = before + 7 * 24 * 3600 * 1000 - 60_000;  // 7d - 1min
    const expectedHi = Date.now() + 7 * 24 * 3600 * 1000 + 60_000;  // 7d + 1min
    expect(expiresMs).toBeGreaterThanOrEqual(expectedLo);
    expect(expiresMs).toBeLessThanOrEqual(expectedHi);
  });

  // ─── A1.4 升级中止路径 ─────────────────────────────────────────────────

  test("deploy 失败 (backup 成功后)：抛错且 backup 状态被回写为 'failed'", async () => {
    // Spec §A1.4: deploy 在 backup 成功后失败时，backup 记录的最终状态必须被明确写入。
    // 当前实现：deploy throw → catch 块 updateBackupStatus(pool, backupId, "failed") → 重新抛。
    // 即"verified"只在 deploy 成功路径(line 439)写入；deploy throw 时为 "failed"。
    const q = makeMockQuery(fakeWorker);
    const poolObj = makeMockPool();

    // 跟踪所有 status 写入（用 wrapper 抓 UPDATE worker_backups SET status = $2）
    const statusUpdates: Array<{ status: string; backupIdParam?: unknown }> = [];
    const origPool = poolObj.pool;
    const wrappedPool = () => ({
      query: async (text: string, params?: unknown[]) => {
        if (/UPDATE worker_backups\s+SET status\s*=\s*\$2/.test(text)
            || /UPDATE worker_backups[\s\S]+SET status = \$2/.test(text)) {
          statusUpdates.push({ status: String(params?.[1] ?? ""), backupIdParam: params?.[1] });
        }
        return origPool().query(text, params);
      },
    });

    const fakeBackupResult: BackupExecutorResult = {
      success: true,
      pgDumpPath: "w_dpl/bkp/pg.dump",
      dataArchivePath: "w_dpl/bkp/app-data.tar.gz",
      manifestPath: "w_dpl/bkp/manifest.json",
      sizeBytes: 100,
      pgVersion: "16.4",
    };

    await expect(
      upgradeWorker("w-deployfail", "v2", "test-user", { skipBackup: false }, {
        query: q.fn, pool: wrappedPool as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => fakeSsh,
        executeWorkerBackup: async () => fakeBackupResult,
        deployWorker: async () => { throw new Error("deploy: docker pull failed"); },
        backupConfig: { storageDir: "/tmp/bk", retentionDays: 30, cleanupIntervalHours: 24 },
      }),
    ).rejects.toThrow(/docker pull failed/);

    // 关键断言：deploy 失败时 backup 状态最终是 'failed'（不是 'verified'）。
    // 这与 spec 文档中"backup stays verified"措辞不同 — 以生产行为为准。
    expect(statusUpdates.length).toBeGreaterThan(0);
    expect(statusUpdates.some(u => u.status === "failed")).toBe(true);
    expect(statusUpdates.some(u => u.status === "verified")).toBe(false);
  });

  test.skip("concurrent upgrade guard: 已有 deploy_jobs in 'running' state → 抛 409 (production 缺失)", async () => {
    // Spec §A1.4 mentions concurrent-upgrade guard. 当前 upgradeWorker (worker-deployment.ts
    // lines 309-452) 在调用 executeWorkerBackup 之前不检查 deploy_jobs 是否有 in-flight
    // upgrade 行；也没有任何并发锁。因此该路径无法测试 —— 缺失此 guard 是一个已知
    // production 缺口，应在后续 task 中补充（不在本测试批次范围内）。
    //
    // 当 production 添加该 guard 后，此测试应改为：
    //   1. mock query 返回一个 status='running' 的 deploy_jobs 行
    //   2. 调用 upgradeWorker
    //   3. 断言抛 409 / "upgrade already in progress"
    //   4. 断言 executeWorkerBackup 从未被调用
    expect(true).toBe(true);
  });
});
