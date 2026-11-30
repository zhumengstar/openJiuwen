// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Tests for Task 7: DA-managed docker labels on `docker run` commands.
//
// Strategy:
//   1. Unit-test `buildDockerLabels()` directly — verifies exact label format.
//   2. Integration-test `deployWorkerStack` — verifies orgId flows from
//      WorkerStackOpts through to the deployWorker call (using the same
//      DI pattern as worker-deployment-stack.test.ts).
//
// `deployWorker` itself uses legacy connectSsh (ssh2 Client directly), so it
// cannot be tested with MockSshExecutor. The label construction logic is
// extracted into `buildDockerLabels()` for direct testability.

import { describe, test, expect, mock } from "bun:test";
import type { SshExecutor, SshExecResult } from "../../src/domain/ssh-executor";
import type { PgCredentials } from "../../src/domain/worker-pg-credentials";
import type { DeployResult, DeployOpts } from "../../src/domain/worker-deployment";
import {
  buildDockerLabels,
  deployWorkerStack,
  validateDeployInputs,
} from "../../src/domain/worker-deployment";

// --- Shared test helpers (same pattern as worker-deployment-stack.test.ts) ---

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

// --- Tests ---

describe("buildDockerLabels", () => {
  test("包含 da-managed, da-worker-id, da-org-id 三个 label", () => {
    const labels = buildDockerLabels("wkr_test", "org_123");
    expect(labels).toContain("--label da-managed=true");
    expect(labels).toContain("--label da-worker-id=wkr_test");
    expect(labels).toContain("--label da-org-id=org_123");
  });

  test("orgId 为空时省略 da-org-id label", () => {
    const labels = buildDockerLabels("wkr_test");
    expect(labels).toContain("--label da-managed=true");
    expect(labels).toContain("--label da-worker-id=wkr_test");
    expect(labels).not.toContain("--label da-org-id");
  });

  test("orgId 为空字符串时也省略 da-org-id label", () => {
    const labels = buildDockerLabels("wkr_test", "");
    expect(labels).not.toContain("--label da-org-id");
  });
});

describe("deployWorkerStack 传 orgId 到 deployWorker", () => {
  test("orgId 从 WorkerStackOpts 透传到 deployWorker 调用", async () => {
    const { ssh } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w-label"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w-label\n", stderr: "", exitCode: 0 } },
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
        workerId: "w-label",
        imageTag: "da-base-v1",
        initiatedBy: "u1",
        orgId: "org_test_label",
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
    const callOpts = deployWorkerMock.mock.calls[0][0] as { orgId?: string };
    expect(callOpts.orgId).toBe("org_test_label");
  });

  test("不传 orgId 时 deployWorker 的 orgId 为 undefined", async () => {
    const { ssh } = makeMockSsh([
      { match: /docker network inspect/, response: { stdout: '[{"Name":"da-net-w-nolabel"}]\n', stderr: "", exitCode: 0 } },
      { match: /docker ps -a --filter/, response: { stdout: "da-pg-w-nolabel\n", stderr: "", exitCode: 0 } },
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
        workerId: "w-nolabel",
        imageTag: "da-base-v1",
        initiatedBy: "u1",
        // orgId intentionally omitted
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

    const callOpts = deployWorkerMock.mock.calls[0][0] as { orgId?: string };
    expect(callOpts.orgId).toBeUndefined();
  });
});

// --- Injection validation tests (Fix Round 1) ---

function makeValidDeployOpts(overrides: Partial<DeployOpts> = {}): DeployOpts {
  return {
    workerId: "wkr_test123",
    sshHost: "1.2.3.4",
    sshPort: 22,
    sshUser: "root",
    sshPrivateKeyPem: "PEM",
    imageTag: "da-base-v1.0.0",
    source: "docker_pull",
    hubBaseUrl: "https://hub.example.com",
    containerName: "da-app-test",
    envVars: {},
    volumeMounts: [],
    initiatedBy: "u1",
    ...overrides,
  };
}

describe("validateDeployInputs injection防护", () => {
  test("workerId 含 shell 元字符时抛错", () => {
    const opts = makeValidDeployOpts({ workerId: "wkr_evil; rm -rf /" });
    expect(() => validateDeployInputs(opts)).toThrow(/invalid workerId/);
  });

  test("orgId 含 shell 元字符时抛错", () => {
    const opts = makeValidDeployOpts({ orgId: "org_x'; cat /etc/passwd" });
    expect(() => validateDeployInputs(opts)).toThrow(/invalid orgId/);
  });

  test("合法 workerId 和 orgId 不抛错", () => {
    const opts = makeValidDeployOpts({
      workerId: "wkr_abc123",
      orgId: "org_xyz789",
    });
    expect(() => validateDeployInputs(opts)).not.toThrow();
  });
});
