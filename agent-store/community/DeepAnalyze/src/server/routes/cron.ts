// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Cron API Routes
// REST API for managing scheduled cron jobs
// =============================================================================

import { Hono } from "hono";
import { CronService } from "../../services/cron/service.js";
import { startCronScheduler } from "../../services/cron/scheduler-lifecycle.js";
import type { CreateCronJobRequest, UpdateCronJobRequest } from "../../services/cron/types.js";
import { tenantOf } from "../utils/tenant.js";
import { authBridge } from "../middleware/auth-bridge.js";
import { logErrorOutput } from '../../utils/logger.js';
import { CronExecutionJournal } from "../../services/cron/execution-journal.js";


export function createCronRoutes(): Hono {
  const router = new Hono();
  const service = new CronService();

  // 跨派发边界还原认证上下文（SEC-003 M2）：生产装配中本子应用经
  // cronRoutes.fetch(newRequest) 惰性派发（app.ts），user 由派发器总是
  // 覆盖/删除的 x-da-auth-user 头桥接进来，这里在所有路由之前还原——
  // 否则 tenantOf(c) 恒取 default-user，所有组织共用同一 cron 命名空间。
  // authBridge 仅在 c.get("user") 为空时还原：直接挂载（app.route 测试）
  // 下外层 c.set("user") 优先生效。
  router.use("*", authBridge);
  router.get("/executions", async (c) => c.json(await new CronExecutionJournal().list(tenantOf(c))));

  // Start the scheduler on first API call
  function ensureScheduler() {
    return startCronScheduler();
  }

  // -----------------------------------------------------------------------
  // Job CRUD
  // -----------------------------------------------------------------------

  /** List all cron jobs */
  router.get("/jobs", async (c) => {
    ensureScheduler();
    // SEC-003 M2：租户作用域列表（tenantOf(c) → forTenant(t).cronJob.list）
    const jobs = await service.listJobs(tenantOf(c));
    return c.json(jobs);
  });

  /** Get single job detail */
  router.get("/jobs/:id", async (c) => {
    const job = await service.getJob(c.req.param("id"), tenantOf(c));
    if (!job) { return c.json({ error: "Job not found" }, 404); }
    return c.json(job);
  });

  /** Create a new cron job */
  router.post("/jobs", async (c) => {
    const body = await c.req.json<CreateCronJobRequest>();

    if (!body.name?.trim()) { return c.json({ error: "任务名称不能为空" }, 400); }
    if (!body.schedule?.trim()) { return c.json({ error: "cron 表达式不能为空" }, 400); }
    // Either message or action must be provided
    if (!body.message?.trim() && !body.action) {
      return c.json({ error: "执行消息或系统动作必须提供一项" }, 400);
    }

    try {
      // SEC-003 M2：create 载荷租户 = 认证租户（body 伪造的 tenantId 无效）
      const job = await service.createJob(body, tenantOf(c));
      ensureScheduler();
      return c.json(job, 201);
    } catch (err) {
      return c.json({ error: err instanceof Error ? err.message : "创建失败" }, 400);
    }
  });

  /** Update a cron job */
  router.put("/jobs/:id", async (c) => {
    const body = await c.req.json<UpdateCronJobRequest>();
    try {
      const job = await service.updateJob(c.req.param("id"), body, tenantOf(c));
      if (!job) { return c.json({ error: "Job not found" }, 404); }
      return c.json(job);
    } catch (err) {
      return c.json({ error: err instanceof Error ? err.message : "更新失败" }, 400);
    }
  });

  /** Delete a cron job */
  router.delete("/jobs/:id", async (c) => {
    const ok = await service.deleteJob(c.req.param("id"), tenantOf(c));
    if (!ok) { return c.json({ error: "Job not found" }, 404); }
    return c.json({ success: true });
  });

  /** Manually execute a job */
  router.post("/jobs/:id/run", async (c) => {
    const id = c.req.param("id");
    // SEC-003 M2：手动执行同样过租户 getJob —— 跨租户 404，不得触发系统执行
    const job = await service.getJob(id, tenantOf(c));
    if (!job) { return c.json({ error: "Job not found" }, 404); }

    // Execute in background with the authenticated tenant preserved.
    const scheduler = ensureScheduler();
    void scheduler.executeJob(id, undefined, tenantOf(c)).catch((err) => {
      logErrorOutput("[CronAPI] Manual execution error:", err);
    });

    return c.json({ success: true, message: "任务已触发" });
  });

  /** Validate a cron expression */
  router.post("/validate", async (c) => {
    const { schedule } = await c.req.json<{ schedule: string }>();
    if (!schedule) { return c.json({ error: "schedule is required" }, 400); }

    const valid = service.validateSchedule(schedule);
    const description = valid ? service.describeSchedule(schedule) : "";
    const nextRun = valid ? service.calculateNextRun(schedule) : null;

    return c.json({ valid, description, nextRun });
  });

  return router;
}
