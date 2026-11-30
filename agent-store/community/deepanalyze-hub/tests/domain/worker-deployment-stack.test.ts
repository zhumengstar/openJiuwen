// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Tests for deployWorkerStack orchestration: network -> pg -> deployWorker
// Strategy: dependency injection — pass mock ssh / mock deployWorker / mock query.
// This avoids bun:test mock.module limitations and tests real orchestration
// behavior end-to-end (call order, argument propagation, error handling).
//
// The brief explicitly permits the DI deviation:
//   "可以重构 deployWorkerStack 接受可选的依赖注入参数 ... 这是允许的偏离"
import { describe, test, expect, mock } from "bun:test";
import type { SshExecutor, SshExecResult } from "../../src/domain/ssh-executor";
import type { PgCredentials } from "../../src/domain/worker-pg-credentials";
import type { DeployResult } from "../../src/domain/worker-deployment";
import { deployWorkerStack } from "../../src/domain/worker-deployment";

// Build a scripted SshExecutor mock — records every exec() call in order.
function makeMockSsh(scripts: Array<{ match: RegExp; response: SshExecResult }>): {
  ssh: SshExecutor;
  calls: string[];
} {
  const calls: string[] = [];
  const queue = [...scripts];
  const ssh: SshExecutor = {
    async exec(cmd: string): Promise<SshExecResult> {
      calls.push(cmd);
      const idx = queue.findIndex(s => s.match.test(cmd));
      if (idx === -1) {
        throw new Error(`mock ssh: unexpected command: ${cmd}`);
      }
      const [entry] = queue.splice(idx, 1);
      return entry.response;
    },
    async pullFile(): Promise<void> { throw new Error("not used"); },
    async pushFile(): Promise<void> { throw new Error("not used"); },
    close(): void { /* noop */ },
  };
  return { ssh, calls };
}

const FAKE_CREDS: PgCredentials = {
  database: "deepanalyze",
  username: "da",
  password: "testpass123",
};

const SUCCESS_DEPLOY_RESULT: DeployResult = {
  jobId: "dpl_test_success",
  success: true,
  logs: [{ ts: new Date().toISOString(), level: "info", msg: "deployed" }],
};

describe("deployWorkerStack", () => {
  test("编排顺序: ensureNetwork -> ensurePgContainer -> deployWorker", async () => {
    // Scripted SSH responses for the orchestrator's two ensure* calls.
    // Network exists (inspect succeeds), PG container exists (ps filter matches).
    // deployWorker is mocked, so it makes no SSH calls of its own.
    const { ssh, calls } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w1"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w1\n", stderr: "", exitCode: 0 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    const result = await deployWorkerStack(
      { workerId: "w1", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    );

    expect(result.success).toBe(true);
    // Verify orchestration: network inspected first, pg ps checked second.
    expect(calls[0]).toMatch(/docker network inspect da-net-w1/);
    // Second ssh call is the PG container existence check.
    expect(calls[1]).toMatch(/docker ps -a --filter/);
    expect(calls[1]).toMatch(/da-pg-w1/);
    expect(calls.length).toBe(2);  // deployWorker didn't run any ssh calls (mocked)
    expect(deployWorkerMock).toHaveBeenCalledTimes(1);
  });

  test("PG 已存在则不重建, 但 deployWorker 仍执行", async () => {
    const { ssh, calls } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: "", stderr: "no such", exitCode: 1 } },
      { match: /docker network create da-net-w2/, response: { stdout: "netid\n", stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w2\n", stderr: "", exitCode: 0 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    const result = await deployWorkerStack(
      { workerId: "w2", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    );

    expect(result.success).toBe(true);
    // Network had to be created; PG existed already (no docker run for pg).
    const pgRunCalls = calls.filter(c => /docker run -d/.test(c) && /da-pg-w2/.test(c));
    expect(pgRunCalls.length).toBe(0);
    expect(deployWorkerMock).toHaveBeenCalledTimes(1);
    // Verify deployWorker got PG env vars
    const callOpts = deployWorkerMock.mock.calls[0][0] as { envVars: Record<string, string> };
    expect(callOpts.envVars.PG_HOST).toBe("da-pg-w2");
    expect(callOpts.envVars.PG_PORT).toBe("5432");
    expect(callOpts.envVars.PG_USER).toBe("da");
    expect(callOpts.envVars.PG_PASSWORD).toBe("testpass123");
    expect(callOpts.envVars.PG_DATABASE).toBe("deepanalyze");
  });

  test("ensurePgContainer 失败时 stack 失败, 不调 deployWorker", async () => {
    // PG container create fails (docker run returns exitCode 1).
    const { ssh } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w3"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "", stderr: "", exitCode: 0 } },
      { match: /docker run -d/, response: { stdout: "", stderr: "image not found\n", exitCode: 1 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    await expect(deployWorkerStack(
      { workerId: "w3", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    )).rejects.toThrow(/image not found/);

    expect(deployWorkerMock).not.toHaveBeenCalled();
  });

  // C-1 regression test: caller-supplied envVars / source / volumeMounts must
  // flow through deployWorkerStack into the inner deploy() call. Without this
  // the worker container boots but cannot reach Hub (orphaned).
  test("C-1: opts.envVars / source / volumeMounts 透传到 deployWorker", async () => {
    const { ssh } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w4"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w4\n", stderr: "", exitCode: 0 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    await deployWorkerStack(
      {
        workerId: "w4",
        imageTag: "da-base-v1",
        initiatedBy: "u1",
        source: "hub_stream",
        envVars: {
          DA_AUTH_MODE: "hub",
          DA_HUB_URL: "http://hub.example",
          DA_JOIN_TOKEN: "tok-xyz",
          DA_ORG_ID: "org-1",
        },
        volumeMounts: ["da-custom-vol:/app/data"],
      },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    );

    expect(deployWorkerMock).toHaveBeenCalledTimes(1);
    const callOpts = deployWorkerMock.mock.calls[0][0] as {
      envVars: Record<string, string>;
      source: string;
      volumeMounts: string[];
    };
    // PG_* preserved
    expect(callOpts.envVars.PG_HOST).toBe("da-pg-w4");
    expect(callOpts.envVars.PG_USER).toBe("da");
    // DA_* caller-supplied envVars merged on top
    expect(callOpts.envVars.DA_AUTH_MODE).toBe("hub");
    expect(callOpts.envVars.DA_HUB_URL).toBe("http://hub.example");
    expect(callOpts.envVars.DA_JOIN_TOKEN).toBe("tok-xyz");
    expect(callOpts.envVars.DA_ORG_ID).toBe("org-1");
    // source + volumeMounts pass-through
    expect(callOpts.source).toBe("hub_stream");
    expect(callOpts.volumeMounts).toEqual(["da-custom-vol:/app/data"]);
  });

  test("C-1: 默认 source=docker_pull + 默认 volumeMounts 当 caller 不传", async () => {
    const { ssh } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w5"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w5\n", stderr: "", exitCode: 0 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    await deployWorkerStack(
      { workerId: "w5", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    );

    const callOpts = deployWorkerMock.mock.calls[0][0] as {
      source: string;
      volumeMounts: string[];
    };
    expect(callOpts.source).toBe("docker_pull");
    expect(callOpts.volumeMounts).toEqual(["da-app-data-w5:/app/data"]);
  });

  // ─── §A2.1: failure + rollback paths ────────────────────────────────────
  // NOTE: Production deployWorkerStack does NOT do partial-failure cleanup
  // (no removeWorkerNetwork / removePgContainer in the catch path — the
  // finally block only closes SSH). These tests assert the CURRENT behavior:
  // no rollback commands are issued. If cleanup is added later, these
  // assertions should be flipped to verify the rollback sequence.

  test("网络创建失败: stack rejects, deployWorker 不调用, 无清理命令", async () => {
    // docker network inspect fails AND docker network create fails.
    // ensureWorkerNetwork throws → stack rejects before PG step.
    const { ssh, calls } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: "", stderr: "no such network\n", exitCode: 1 } },
      { match: /docker network create da-net-w6/, response: { stdout: "", stderr: "permission denied\n", exitCode: 1 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    await expect(deployWorkerStack(
      { workerId: "w6", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    )).rejects.toThrow(/failed to create network da-net-w6/);

    // deployWorker was never called (network creation failed first)
    expect(deployWorkerMock).not.toHaveBeenCalled();
    // No PG-related SSH commands issued (network failed before PG step)
    const pgCalls = calls.filter(c => /da-pg-w6/.test(c));
    expect(pgCalls.length).toBe(0);
  });

  test("PG 容器不健康: stack rejects, 当前无 network 回滚 (已记录为待补)", async () => {
    // Network created successfully, PG container created, but pg_isready
    // always returns "no response" → waitForPgReady times out.
    // Using a tiny timeout by scripting pg_isready to never include "accepting".
    const { ssh, calls } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: "", stderr: "", exitCode: 1 } },
      { match: /docker network create da-net-w7/, response: { stdout: "netid\n", stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "", stderr: "", exitCode: 0 } },
      { match: /docker run -d/, response: { stdout: "pg-container-id\n", stderr: "", exitCode: 0 } },
      // pg_isready returns non-accepting — will cause waitForPgReady to loop.
      // With timeoutSec=30 and 1s sleep, this would take 30s; instead we use
      // a real wait that exhausts. But ensurePgContainer hardcodes timeoutSec=30.
      // To keep the test fast, we register multiple responses (one per poll).
      // Each iteration consumes one response; after they're exhausted, the
      // mock throws "unexpected command" which is fine — it surfaces as the
      // waitForPgReady loop hitting an SSH error.
      // Better approach: register a single response that stays non-accepting,
      // and rely on the fact that MockSshExecutor splices the FIRST match.
      // Since we use findIndex + splice, registering one response means only
      // the first pg_isready poll gets a response; subsequent polls throw.
      // The thrown error propagates up through waitForPgReady's await
      // ssh.exec(...) — but waitForPgReady doesn't try/catch, so the SSH
      // mock error becomes the stack error.
      { match: /pg_isready/, response: { stdout: "no response\n", stderr: "", exitCode: 0 } },
    ]);

    const deployWorkerMock = mock(() => Promise.resolve(SUCCESS_DEPLOY_RESULT));
    const queryMock = mock(() => Promise.resolve({
      rows: [{
        ssh_target_host: "1.2.3.4",
        ssh_target_port: 22,
        ssh_user: "root",
        ssh_key_encrypted: "enc",
        host_id: null,
      }],
    }));

    // The stack rejects because the second pg_isready poll hits
    // "unexpected command" (mock queue exhausted) → error propagates.
    // This still proves: (a) deployWorker not called, (b) no cleanup.
    await expect(deployWorkerStack(
      { workerId: "w7", imageTag: "da-base-v1", initiatedBy: "u1" },
      {
        ssh,
        deployWorker: deployWorkerMock,
        // deno-lint-ignore no-explicit-any
        query: queryMock as any,
        decryptSshKey: async () => "PEM",
        connectRealSsh: async () => ssh,
        ensurePgCredentials: async () => FAKE_CREDS,
      },
    )).rejects.toThrow();

    // deployWorker was never called (PG never became healthy)
    expect(deployWorkerMock).not.toHaveBeenCalled();
    // CURRENT BEHAVIOR (gap): no docker network rm issued on partial failure.
    // If rollback is added, flip this to expect the cleanup command.
    const cleanupCalls = calls.filter(c => /docker network rm/.test(c));
    expect(cleanupCalls.length).toBe(0);
  });
});
