// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { resolveSshCredentials, connectSshForWorker, decryptSshKey } from "../../src/domain/worker-ssh";
import { LocalSpawnExecutor } from "../../src/domain/local-spawn-executor";
import { encryptString } from "../../src/core/crypto";

// 所有 test 都用 DI mock — 不真连 SSH、不真查 DB

describe("resolveSshCredentials", () => {
  test("workers 行齐全 → source='worker'", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: "w-host",
            ssh_target_port: 22,
            ssh_user: "w-user",
            ssh_key_encrypted: "ENC_KEY",
            host_id: null,
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", {}, { query: mockQuery as any });
    expect(r.host).toBe("w-host");
    expect(r.user).toBe("w-user");
    expect(r.encryptedKey).toBe("ENC_KEY");
    expect(r.source).toBe("worker");
  });

  test("workers 部分字段 null + host_server 行齐全 → source='host_server'", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: null,
            ssh_target_port: null,
            ssh_user: "w-user",  // workers 显式值优先
            ssh_key_encrypted: null,
            host_id: "hs-1",
          }],
        };
      }
      if (text.includes("FROM host_servers")) {
        return {
          rows: [{
            ssh_target_host: "hs-host",
            ssh_target_port: 2222,
            ssh_user: "hs-user",
            ssh_key_encrypted: "HS_ENC_KEY",
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", {}, { query: mockQuery as any });
    expect(r.host).toBe("hs-host");
    expect(r.port).toBe(2222);
    expect(r.user).toBe("w-user");  // workers 显式值优先于 host_server
    expect(r.encryptedKey).toBe("HS_ENC_KEY");
    expect(r.source).toBe("host_server");
  });

  test("opts.hostServerId 显式覆盖 workers.host_id", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: null,
            ssh_target_port: null,
            ssh_user: null,
            ssh_key_encrypted: null,
            host_id: "hs-default",
          }],
        };
      }
      // host_servers 查询应使用 opts.hostServerId 而非 host_id
      if (text.includes("FROM host_servers") && text.includes("$1")) {
        // 验证查询的 id 是显式指定的（这里通过返回不同 host 来标识）
        return {
          rows: [{
            ssh_target_host: "hs-explicit",
            ssh_target_port: 22,
            ssh_user: "explicit-user",
            ssh_key_encrypted: "EXPLICIT_KEY",
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", { hostServerId: "hs-explicit-id" }, { query: mockQuery as any });
    expect(r.host).toBe("hs-explicit");
    expect(r.source).toBe("host_server");
  });

  test("所有字段 null（worker 和 host_server 都查不到）→ throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: null, ssh_target_port: null, ssh_user: null, ssh_key_encrypted: null, host_id: null }] });
    await expect(
      resolveSshCredentials("w1", {}, { query: mockQuery as any }),
    ).rejects.toThrow(/no SSH credentials for worker w1/i);
  });

  test("workerId 不存在 → throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [] });
    await expect(
      resolveSshCredentials("w-none", {}, { query: mockQuery as any }),
    ).rejects.toThrow(/not found/i);
  });
});

describe("connectSshForWorker", () => {
  test("happy path — resolve + decrypt + connect", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return { rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] };
      }
      return { rows: [] };
    };
    const mockDecrypt = async (s: string) => `decrypted(${s})`;
    const sshMock = { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }), close: () => {} } as any;
    const mockConnect = async (opts: any) => {
      if (opts.privateKey !== "decrypted(ENC)") throw new Error("decrypt not applied");
      return sshMock;
    };
    const { ssh, ownsSsh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: mockDecrypt,
      connectRealSsh: mockConnect as any,
    });
    expect(ssh).toBe(sshMock);
    expect(ownsSsh).toBe(true);
  });

  test("connectSshForWorker surfaces decrypt error without double-wrap (T6-M)", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] });
    // Mock simulates the REAL decryptSshKey which already wraps with the prefix.
    // Combined with the (buggy) outer wrap in connectSshForWorker, this would
    // produce "failed to decrypt ssh key: failed to decrypt ssh key: bad key".
    const failingDecrypt = async () => {
      throw new Error("failed to decrypt ssh key: bad key");
    };
    await expect(
      connectSshForWorker("w1", {}, {
        query: mockQuery as any,
        decryptSshKey: failingDecrypt,
        connectRealSsh: async () => { throw new Error("should not reach"); },
      }),
    ).rejects.toThrow(/^failed to decrypt ssh key: bad key$/);

    // Verify NO double-wrap by checking the message doesn't contain the prefix twice
    try {
      await connectSshForWorker("w1", {}, {
        query: mockQuery as any,
        decryptSshKey: failingDecrypt,
        connectRealSsh: async () => { throw new Error("should not reach"); },
      });
    } catch (e: any) {
      const matches = e.message.match(/failed to decrypt ssh key/g);
      expect(matches?.length ?? 0).toBe(1);
    }
  });

  test("connect 失败 → throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] });
    await expect(
      connectSshForWorker("w1", {}, {
        query: mockQuery as any,
        decryptSshKey: async (s) => `dec(${s})`,
        connectRealSsh: async () => { throw new Error("conn refused"); },
      }),
    ).rejects.toThrow(/conn refused/i);
  });
});

describe("decryptSshKey", () => {
  test("成功解密 — 透传 decryptString", async () => {
    // decryptString 是同步的；decryptSshKey 包装为 async + try/catch
    const result = await decryptSshKey(encryptString("hello"));
    expect(result).toBe("hello");
  });

  test("解密失败 — 包装错误消息", async () => {
    await expect(decryptSshKey("not-valid-base64-or-tag")).rejects.toThrow(/failed to decrypt ssh key:/i);
  });
});

// ============================================================================
// Additional edge cases (spec §A3.1)
// ============================================================================
describe("connectSshForWorker port propagation (spec §A3.1)", () => {
  // Verifies that when a worker row has ssh_target_port=null and host_server
  // provides ssh_target_port=2222, that port value flows through
  // connectSshForWorker → connectRealSsh. Existing tests only verified
  // resolveSshCredentials in isolation; this confirms the full chain.
  test("host_server ssh_target_port 流经 connectSshForWorker 到 connectRealSsh", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: null,    // forces host_server fallback
            ssh_target_port: null,    // ← worker port missing
            ssh_user: "w-user",
            ssh_key_encrypted: null,
            host_id: "hs-1",
          }],
        };
      }
      if (text.includes("FROM host_servers")) {
        return {
          rows: [{
            ssh_target_host: "hs-host",
            ssh_target_port: 2222,    // ← host_server provides the port
            ssh_user: "hs-user",
            ssh_key_encrypted: "HS_ENC_KEY",
          }],
        };
      }
      return { rows: [] };
    };

    let capturedPort: number | undefined;
    const mockConnect = async (opts: { host: string; port: number; username: string; privateKey: string }) => {
      capturedPort = opts.port;
      return { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }), close: () => {} } as any;
    };

    await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: async (s) => `dec(${s})`,
      connectRealSsh: mockConnect as any,
    });

    // The port from host_server (2222) must reach connectRealSsh.
    expect(capturedPort).toBe(2222);
  });

  // Verifies the ownsSsh contract on connectSshForWorker: production always
  // returns ownsSsh=true because connectSshForWorker itself opens the SSH
  // connection (it never receives a caller-provided SshExecutor). This is a
  // documentation test — it pins the contract so a future refactor that
  // accidentally flips ownsSsh to false would surface here.
  //
  // Note: the brief mentions an "opts.ownsSsh=true: caller-provided ssh" case,
  // but connectSshForWorker's API does NOT accept a caller-provided SshExecutor.
  // The ownsSsh=false path is exercised by `migrateWorker` when deps.ssh is
  // provided (see tests/scripts/migrate-workers-to-b.test.ts). We pin the
  // connectSshForWorker contract here instead.
  test("connectSshForWorker 始终 ownsSsh=true（连接由 helper 自己打开）", async () => {
    const mockQuery = async (_text: string) => ({
      rows: [{
        ssh_target_host: "h",
        ssh_target_port: 22,
        ssh_user: "u",
        ssh_key_encrypted: "ENC",
        host_id: null,
      }],
    });
    const sshMock = { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }), close: () => {} } as any;
    const { ownsSsh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: async (s) => `dec(${s})`,
      connectRealSsh: async () => sshMock,
    });
    expect(ownsSsh).toBe(true);
  });
});

describe("connectSshForWorker loopback 分支", () => {
  test("host_server.labels.loopback=true 时返回 LocalSpawnExecutor", async () => {
    const mockQuery = async (text: string, params?: unknown[]) => {
      if (text.includes("FROM workers")) {
        return { rows: [{
          ssh_target_host: null, ssh_target_port: null,
          ssh_user: null, ssh_key_encrypted: null, host_id: "hs_loopback",
        }] };
      }
      if (text.includes("FROM host_servers")) {
        return { rows: [{
          ssh_target_host: "127.0.0.1", ssh_target_port: 22, ssh_user: "root",
          ssh_key_encrypted: null, labels: { loopback: true },
        }] };
      }
      return { rows: [] };
    };

    const { ssh, ownsSsh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
    });
    expect(ssh).toBeInstanceOf(LocalSpawnExecutor);
    expect(ownsSsh).toBe(true);
  });

  test("loopback=false 时仍走 connectRealSsh", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return { rows: [{
          ssh_target_host: "10.0.1.5", ssh_target_port: 22,
          ssh_user: "root", ssh_key_encrypted: "enc-key", host_id: "hs_remote",
        }] };
      }
      if (text.includes("FROM host_servers")) {
        return { rows: [{
          ssh_target_host: "10.0.1.5", ssh_target_port: 22, ssh_user: "root",
          ssh_key_encrypted: "enc-key", labels: {},
        }] };
      }
      return { rows: [] };
    };
    const mockDecrypt = async (s: string) => `decrypted(${s})`;
    const sshMock = { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }) } as any;
    let connectCalled = false;
    const mockConnect = async (opts: any) => {
      connectCalled = true;
      expect(opts.host).toBe("10.0.1.5");
      return sshMock;
    };
    const { ssh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: mockDecrypt,
      connectRealSsh: mockConnect as any,
    });
    expect(connectCalled).toBe(true);
    expect(ssh).toBe(sshMock);
  });
});
