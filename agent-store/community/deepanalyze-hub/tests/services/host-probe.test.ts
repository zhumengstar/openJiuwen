// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { probeHost, parseNvidiaSmiGpus, parseNvidiaSmiApps, parseDockerInspect } from "../../src/services/host-probe";
import type { SshExecutor } from "../../src/domain/ssh-executor";

function mockSsh(responses: Record<string, { stdout: string; stderr: string; exitCode: number }>): SshExecutor {
  return {
    async exec(cmd: string) {
      for (const key of Object.keys(responses)) {
        if (cmd.includes(key)) return responses[key];
      }
      return { stdout: "", stderr: "no mock", exitCode: 1 };
    },
    async pullFile() { throw new Error("not implemented"); },
    async pushFile() { throw new Error("not implemented"); },
    close() {},
  };
}

describe("probeHost parsers", () => {
  test("parseNvidiaSmiGpus 解析 CSV", () => {
    const csv = `0, GPU-aa, A100, 40960 MiB, 0 MiB\n1, GPU-bb, A100, 40960 MiB, 2048 MiB\n`;
    const gpus = parseNvidiaSmiGpus(csv);
    expect(gpus).toHaveLength(2);
    expect(gpus[0].index).toBe(0);
    expect(gpus[0].uuid).toBe("GPU-aa");
    expect(gpus[0].total_memory_mb).toBe(40960);
    expect(gpus[1].used_memory_mb).toBe(2048);
  });

  test("parseNvidiaSmiApps 解析 CSV", () => {
    const csv = `12345, GPU-aa, 2048 MiB\n99999, GPU-bb, 36000 MiB\n`;
    const apps = parseNvidiaSmiApps(csv);
    expect(apps).toHaveLength(2);
    expect(apps[0].pid).toBe(12345);
    expect(apps[1].gpu_uuid).toBe("GPU-bb");
  });

  test("parseDockerInspect 解析多容器", () => {
    const out = `abc123|100|[{"DeviceIDs":["0","1"]}]\ndef456|200|[{"DeviceIDs":["0"]}]\n`;
    const containers = parseDockerInspect(out);
    expect(containers).toHaveLength(2);
    expect(containers[0].pid).toBe(100);
    expect(containers[0].device_ids).toEqual([0, 1]);
    expect(containers[1].container_id).toBe("def456");
  });
});

describe("probeHost", () => {
  test("SSH 不通时返回 ok=false", async () => {
    const brokenSsh: SshExecutor = {
      async exec() { throw new Error("SSH timeout"); },
      async pullFile() { throw new Error(); },
      async pushFile() { throw new Error(); },
      close() {},
    };
    const r = await probeHost("hs_test", brokenSsh);
    expect(r.ok).toBe(false);
  });

  test("完整扫描：3 张 GPU 三态分类", async () => {
    // Brief bug fix: the brief's mock keys "free -m" and "df -BG" match the
    // piped commands, but the mock return values were the *raw* command
    // output (with header row). The parser expects post-awk output.
    // Fix: use keys that match the FULL piped command signature so the mock
    // is unambiguous, AND return the post-awk output the parser expects.
    const ssh = mockSsh({
      "echo ok": { stdout: "ok", stderr: "", exitCode: 0 },
      "nvidia-smi --query-gpu": {
        stdout: `0, GPU-aa, A100, 40960 MiB, 0 MiB
1, GPU-bb, A100, 40960 MiB, 2048 MiB
2, GPU-cc, A100, 40960 MiB, 36000 MiB
`, stderr: "", exitCode: 0,
      },
      "nvidia-smi --query-compute-apps": {
        stdout: `100, GPU-bb, 2048 MiB
999, GPU-cc, 36000 MiB
`, stderr: "", exitCode: 0,
      },
      "docker ps": { stdout: "abc123\n", stderr: "", exitCode: 0 },
      "docker inspect": {
        stdout: `abc123|100|[{"DeviceIDs":["1"]}]
`, stderr: "", exitCode: 0,
      },
      // KEY FIX: include the awk portion in the key so it matches the full
      // piped command. Return POST-AWK output (what the parser expects to
      // receive after the shell processes the pipe).
      "free -m | awk": { stdout: "256000 10240\n", stderr: "", exitCode: 0 },
      "df -BG / | awk": { stdout: "2000G 800G\n", stderr: "", exitCode: 0 },
      "nproc": { stdout: "64\n", stderr: "", exitCode: 0 },
    });
    const r = await probeHost("hs_test", ssh, {
      dockerLabelWorkerId: new Map([["abc123", "wkr_test"]]),
    });
    expect(r.ok).toBe(true);
    expect(r.devices).toHaveLength(3);
    expect(r.devices.map((d) => d.classified_as)).toEqual(["free", "da", "external"]);
    expect(r.cpu_cores).toBe(64);
    expect(r.mem_total_mb).toBe(256000);
    expect(r.mem_used_mb).toBe(10240);
    expect(r.disk_used_gb).toBe(800);
  });
});
