// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/src/server/routes/host-servers.ts
import { Hono } from "hono";
import { z } from "zod";
import { HostServerRepo, CreateHostServerInput } from "../../domain/host-server";
import type { HostServer } from "../../domain/host-server";
import { getPortUsage } from "../../domain/port-allocation";
import { getPool } from "../../store/pg";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission";
import { connectRealSsh } from "../../domain/ssh-executor.js";
import { LocalSpawnExecutor } from "../../domain/local-spawn-executor.js";
import { decryptSshKey } from "../../domain/worker-ssh.js";
import { probeHost, type ProbeResult } from "../../services/host-probe.js";

/**
 * Strip sensitive fields (ssh_key_encrypted ciphertext, ssh_key_salt) from a
 * HostServer before returning it in any HTTP response body.
 * The DB row keeps the ciphertext for internal use (SSH connection setup);
 * API consumers should never see it.
 */
function sanitize<T extends HostServer | null | undefined>(hs: T): T {
  if (hs == null) return hs;
  // Shallow-copy and delete — avoids accidental leak via shared reference.
  const safe = { ...hs } as Partial<HostServer>;
  delete safe.ssh_key_encrypted;
  delete safe.ssh_key_salt;
  return safe as T;
}

/**
 * Format ProbeResult (internal service shape) into the API response shape.
 * Devices are flattened to a GPU-only array (cpu/mem/disk already top-level).
 */
function formatHardware(result: ProbeResult) {
  return {
    cpu_cores: result.cpu_cores,
    memory_total_mb: result.mem_total_mb,
    memory_used_mb: result.mem_used_mb,
    disk_total_gb: result.disk_total_gb,
    disk_used_gb: result.disk_used_gb,
    gpus: result.devices.map((d) => ({
      index: d.device_id,
      uuid: d.gpu_uuid ?? "",
      name: d.model ?? "",
      total_memory_mb: d.total_memory_mb ?? 0,
      used_memory_mb: d.used_memory_mb ?? 0,
      classified_as: d.classified_as,
    })),
  };
}

export function createHostServerRoutes(): Hono {
  const router = new Hono();
  const repo = new HostServerRepo(() => getPool());

  /**
   * PATCH 输入校验：列白名单 + 类型检查 + 严格拒绝未知 key。
   * 配合 domain 层的 UPDATEABLE_HOST_SERVER_FIELDS 形成防御纵深。
   *
   * 客户端传明文 PEM 为 ssh_private_key_pem；路由内部转写为
   * ssh_key_encrypted 并交给 HostServerRepo（后者调用 encryptString 加密）。
   * ssh_key_encrypted 仍保留在 schema 中以保持向后兼容。
   */
  const patchHostServerSchema = z.object({
    hostname: z.string().min(1).optional(),
    ssh_target_host: z.string().min(1).optional(),
    ssh_target_port: z.number().int().min(1).max(65535).optional(),
    ssh_user: z.string().min(1).optional(),
    // 明文 PEM — 路由内部转写为 ssh_key_encrypted，由 domain 层加密存储。
    ssh_private_key_pem: z.string().optional(),
    // ssh_key_* intentionally NOT .nullable() — clearing SSH keys via PATCH is disallowed;
    // rotate via explicit re-PUT with new key material. See security note in spec backlog.
    ssh_key_encrypted: z.string().optional(),
    ssh_key_salt: z.string().optional(),
    port_range_start: z.number().int().min(1).max(65535).optional(),
    port_range_end: z.number().int().min(1).max(65535).optional(),
    port_block_size: z.number().int().min(1).max(100).optional(),
    cpu_cores: z.number().int().positive().optional(),
    memory_gb: z.number().int().positive().optional(),
    gpu_count: z.number().int().nonnegative().optional(),
    gpu_vram_mb: z.number().int().nonnegative().optional(),
    gpu_model: z.string().nullable().optional(),
    labels: z.record(z.string(), z.unknown()).optional(),
    notes: z.string().nullable().optional(),
    status: z.enum(["active", "maintenance", "retired"]).optional(),
  }).strict();

  // 所有 host-server 操作都要 super_admin（或显式 host_server:manage 权限）
  // 必须先经过 jwtAuth 设置 c.get("isSuperAdmin") / c.get("userPermissions")，
  // 否则 requirePermission 内部 matchPermission 会因 permissions=undefined 抛 TypeError
  router.use("*", jwtAuth, requirePermission("host_server:manage"));

  /**
   * POST /probe — pre-registration probe with inline credentials.
   *
   * Form use case: "测试 SSH + 探测硬件" button in HostServerForm create mode.
   * Accepts plaintext SSH credentials + host info, opens SSH connection, runs
   * probeHost (7-command hardware scan), returns formatted result.
   *
   * IMPORTANT: credentials are NOT persisted — this endpoint is test-only.
   * Use POST / (create) to actually save the host.
   *
   * Returns { ssh_ok, ssh_error?, hardware? } — always 200, never throws.
   * Caller distinguishes success vs failure via ssh_ok field.
   */
  const probeSchema = z.object({
    ssh_target_host: z.string().min(1),
    ssh_target_port: z.number().int().min(1).max(65535).default(22),
    ssh_user: z.string().min(1).default("root"),
    ssh_private_key_pem: z.string().optional(),
    labels: z.record(z.string(), z.unknown()).optional(),
  }).strict();

  router.post("/probe", async (c) => {
    const parsed = probeSchema.safeParse(await c.req.json().catch(() => ({})));
    if (!parsed.success) {
      return c.json({ error: "validation failed", issues: parsed.error.issues }, 400);
    }
    const { ssh_target_host, ssh_target_port, ssh_user, ssh_private_key_pem, labels } = parsed.data;

    // Open SSH connection (or local spawn for loopback)
    let ssh;
    const isLoopback = labels?.loopback === true;
    try {
      if (isLoopback) {
        ssh = new LocalSpawnExecutor();
      } else {
        if (!ssh_private_key_pem) {
          return c.json({
            ssh_ok: false,
            ssh_error: "ssh_private_key_pem required for non-loopback host",
          });
        }
        ssh = await connectRealSsh({
          host: ssh_target_host,
          port: ssh_target_port,
          username: ssh_user,
          privateKey: ssh_private_key_pem,
          readyTimeout: 15_000, // shorter for interactive test
        });
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      return c.json({ ssh_ok: false, ssh_error: `SSH connection failed: ${msg}` });
    }

    try {
      const result = await probeHost("probe-test", ssh);
      if (!result.ok) {
        return c.json({
          ssh_ok: false,
          ssh_error: "SSH connected but probe failed (echo command rejected)",
        });
      }
      return c.json({ ssh_ok: true, hardware: formatHardware(result) });
    } finally {
      ssh.close();
    }
  });

  /**
   * POST /:id/probe — probe an existing host using stored credentials.
   *
   * Form use case: "测试 SSH + 探测硬件" button in edit mode (where the PEM
   * textarea is disabled because the key is encrypted in DB).
   *
   * Same response shape as POST /probe. Does NOT persist the probe result —
   * use the scheduled probeAllHosts job or a future explicit persist endpoint.
   */
  router.post("/:id/probe", async (c) => {
    const hs = await repo.getById(c.req.param("id"));
    if (!hs) return c.json({ error: "not found" }, 404);

    let ssh;
    const isLoopback = hs.labels?.loopback === true;
    try {
      if (isLoopback) {
        ssh = new LocalSpawnExecutor();
      } else {
        if (!hs.ssh_key_encrypted) {
          return c.json({
            ssh_ok: false,
            ssh_error: "no SSH key stored for this host (re-register with key)",
          });
        }
        const privateKey = await decryptSshKey(hs.ssh_key_encrypted);
        ssh = await connectRealSsh({
          host: hs.ssh_target_host,
          port: hs.ssh_target_port,
          username: hs.ssh_user,
          privateKey,
          readyTimeout: 15_000,
        });
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      return c.json({ ssh_ok: false, ssh_error: `SSH connection failed: ${msg}` });
    }

    try {
      const result = await probeHost(hs.id, ssh);
      if (!result.ok) {
        return c.json({
          ssh_ok: false,
          ssh_error: "SSH connected but probe failed (echo command rejected)",
        });
      }
      return c.json({ ssh_ok: true, hardware: formatHardware(result) });
    } finally {
      ssh.close();
    }
  });

  router.post("/", async (c) => {
    const body = await c.req.json<Record<string, unknown>>();
    if (!body.hostname || !body.ssh_target_host) {
      return c.json({ error: "hostname and ssh_target_host required" }, 400);
    }
    try {
      const input = { ...body } as unknown as CreateHostServerInput & {
        ssh_private_key_pem?: string;
      };
      // 客户端传明文 PEM 为 ssh_private_key_pem；内部转写为
      // ssh_key_encrypted，由 HostServerRepo.create 调用 encryptString 加密。
      if (typeof input.ssh_private_key_pem === "string" && input.ssh_private_key_pem.length > 0) {
        input.ssh_key_encrypted = input.ssh_private_key_pem;
      }
      delete input.ssh_private_key_pem;
      const hs = await repo.create(input);
      return c.json(sanitize(hs), 201);
    } catch (e) {
      if (String(e).includes("unique")) return c.json({ error: "hostname exists" }, 409);
      throw e;
    }
  });

  router.get("/", async (c) => {
    // ?include=stats — Dashboard 顶部资源总览聚合数据。
    // 权限仍走 router.use("*", jwtAuth, requirePermission("host_server:manage"))。
    const include = c.req.query("include");
    if (include === "stats") {
      const { getDashboardStats } = await import("../../domain/host-server-stats.js");
      const stats = await getDashboardStats();
      return c.json({ stats });
    }

    const status = c.req.query("status");
    const items = await repo.list(status ? { status } : {});
    return c.json({ items: items.map(sanitize) });
  });

  router.get("/:id", async (c) => {
    const hs = await repo.getById(c.req.param("id"));
    if (!hs) return c.json({ error: "not found" }, 404);
    return c.json(sanitize(hs));
  });

  router.patch("/:id", async (c) => {
    const parseResult = patchHostServerSchema.safeParse(
      await c.req.json().catch(() => ({})),
    );
    if (!parseResult.success) {
      return c.json(
        { error: "validation failed", issues: parseResult.error.issues },
        400,
      );
    }
    const patch: Record<string, unknown> = { ...parseResult.data };
    // 客户端传明文 PEM 为 ssh_private_key_pem；内部转写为
    // ssh_key_encrypted，由 HostServerRepo.update 调用 encryptString 加密。
    if (typeof patch.ssh_private_key_pem === "string" && patch.ssh_private_key_pem.length > 0) {
      patch.ssh_key_encrypted = patch.ssh_private_key_pem;
    }
    delete patch.ssh_private_key_pem;
    const hs = await repo.update(c.req.param("id"), patch as Partial<CreateHostServerInput>);
    if (!hs) return c.json({ error: "not found" }, 404);
    return c.json(sanitize(hs));
  });

  router.delete("/:id", async (c) => {
    await repo.delete(c.req.param("id"));
    return c.json({ ok: true });
  });

  // 端口使用情况（T03 实现具体算法）
  router.get("/:id/port-usage", async (c) => {
    const hs = await repo.getById(c.req.param("id"));
    if (!hs) return c.json({ error: "not found" }, 404);
    const usage = await getPortUsage(() => getPool(), hs.id);
    return c.json({
      host_server_id: hs.id,
      range: [hs.port_range_start, hs.port_range_end],
      block_size: hs.port_block_size,
      allocated: usage,
    });
  });

  // GPU 三态分类汇总 — 供 DeployWorkerModal 主机下拉显示 GPU 余量。
  // 聚合 host_gpu_status (P1 Migration 042) 行，按 classified_as 分组计数。
  // 未知 host_id 返回全 0（语义：没有 GPU 状态记录）。
  router.get("/:id/gpu-summary", async (c) => {
    const id = c.req.param("id");
    const pool = getPool();
    const { rows } = await pool.query<{
      classified_as: string;
      count: string;
    }>(
      `SELECT classified_as, COUNT(*)::text AS count
       FROM host_gpu_status
       WHERE host_id = $1
       GROUP BY classified_as`,
      [id],
    );

    const summary = { total: 0, free: 0, da_used: 0, external_used: 0 };
    for (const r of rows) {
      const n = parseInt(r.count, 10);
      summary.total += n;
      if (r.classified_as === "free") summary.free = n;
      else if (r.classified_as === "da") summary.da_used = n;
      else if (r.classified_as === "external") summary.external_used = n;
    }
    return c.json(summary);
  });

  // GPU 卡级状态 — HostServerDetail 页面「GPU 卡级占用」section。
  // 返回每张 GPU 的 classified_as / 显存 / da_module / processes 明细。
  // DB 存 snake_case；前端期望 camelCase，路由层做转换（含 processes JSONB）。
  router.get("/:id/gpu-status", async (c) => {
    const id = c.req.param("id");
    const pool = getPool();
    const { rows } = await pool.query<{
      device_id: number;
      gpu_uuid: string | null;
      model: string | null;
      total_memory_mb: number | null;
      used_memory_mb: number | null;
      classified_as: "free" | "da" | "external";
      da_worker_id: string | null;
      da_module: string | null;
      processes: Array<{ pid: number; cmd: string; mem_mb: number }> | null;
      last_seen: string;
    }>(
      `SELECT device_id, gpu_uuid, model, total_memory_mb, used_memory_mb,
              classified_as, da_worker_id, da_module, processes, last_seen
       FROM host_gpu_status
       WHERE host_id = $1
       ORDER BY device_id`,
      [id],
    );
    const cards = rows.map((r) => ({
      deviceId: r.device_id,
      gpuUuid: r.gpu_uuid,
      model: r.model,
      totalMemoryMb: r.total_memory_mb,
      usedMemoryMb: r.used_memory_mb,
      classifiedAs: r.classified_as,
      daWorkerId: r.da_worker_id,
      daModule: r.da_module,
      processes: (r.processes ?? []).map((p) => ({
        pid: p.pid,
        usedMemoryMb: p.mem_mb,
      })),
      lastSeen: r.last_seen,
    }));
    return c.json({ cards });
  });

  // 已部署 DA 列表 — HostServerDetail 页面「已部署 DA」section。
  // 返回该主机上所有 workers 行（含 assigned user 名）。
  router.get("/:id/workers", async (c) => {
    const id = c.req.param("id");
    const { getHostWorkers } = await import("../../domain/host-detail.js");
    const workers = await getHostWorkers(id);
    return c.json({ workers });
  });

  // 本机端点 — HostServerDetail 页面「本机端点」section。
  // 返回该主机上所有 worker_endpoints 行。
  router.get("/:id/endpoints", async (c) => {
    const id = c.req.param("id");
    const { getHostEndpoints } = await import("../../domain/host-detail.js");
    const endpoints = await getHostEndpoints(id);
    return c.json({ endpoints });
  });

  return router;
}
