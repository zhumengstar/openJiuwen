// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Chat Message API Routes
// =============================================================================

import { Hono } from "hono";
import { getRepos } from "../../store/repos/index.js";
import { tenantOf } from "../utils/tenant.js";

export const chatRoutes = new Hono();

// POST /send - Send a message to a session
chatRoutes.post("/send", async (c) => {
  const body = await c.req.json<{ sessionId: string; content: string }>();

  if (!body.sessionId || !body.content) {
    return c.json({ error: "sessionId and content are required" }, 400);
  }

  // Verify session exists
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(body.sessionId);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }

  const message = await repos.message.create(body.sessionId, "user", body.content);

  return c.json({ messageId: message.id, status: "created" }, 201);
});

// POST /messages/events - Persist timeline events for a message
// v0.9.4+: 保存前端 EventTracker 计算的精确 events[] 到 message.metadata.events，
// 让刷新/切换 session 后仍能展示完整的 TAOR 循环（思考-行动-观察）细节。
chatRoutes.post("/messages/events", async (c) => {
  const body = await c.req.json<{
    sessionId: string;
    taskId: string;
    events: unknown[];
    firstEventId?: string;
    lastEventId?: string;
  }>();

  if (!body.sessionId || !body.taskId || !Array.isArray(body.events)) {
    return c.json({ error: "sessionId, taskId, and events[] are required" }, 400);
  }

  const repos = await getRepos();
  const session = await repos.forTenant(tenantOf(c)).session.get(body.sessionId);
  if (!session) { return c.json({ error: "Session not found" }, 404); }
  const messages = await repos.message.list(body.sessionId);
  // 通过 metadata.taskId 找到对应的消息
  let targetMsg: { id: string; metadata: Record<string, unknown> } | undefined;
  for (const m of messages) {
    if (m.role !== "assistant") { continue; }
    let meta: Record<string, unknown>;
    try {
      meta = typeof m.metadata === "string" ? JSON.parse(m.metadata || "{}") : (m.metadata || {});
    } catch {
      meta = {};
    }
    if (meta.taskId === body.taskId) {
      targetMsg = { id: m.id, metadata: meta };
      break;
    }
  }

  if (!targetMsg) {
    return c.json({ error: "Message not found for taskId" }, 404);
  }

  // Remote replay metadata is built from the authoritative Java frames by the
  // server. The browser tracker may contain both sides of a paired push, so it
  // must only advance the resume cursors for these messages.
  const hasAuthoritativeRemoteReplay = Array.isArray(targetMsg.metadata.remoteReplayFrames);
  const persistedEvents = hasAuthoritativeRemoteReplay
    ? (Array.isArray(targetMsg.metadata.events) ? targetMsg.metadata.events : [])
    : body.events;
  const updatedMetadata = {
    ...targetMsg.metadata,
    events: persistedEvents,
    ...(typeof body.firstEventId === "string" ? { firstEventId: body.firstEventId } : {}),
    ...(typeof body.lastEventId === "string" ? { lastEventId: body.lastEventId } : {}),
  };

  // 用空 content 调用 updateContent 不行（会覆盖），需要保留原 content
  // 通过 list 拿到原 content
  const originalMsg = messages.find(m => m.id === targetMsg!.id);
  const originalContent = originalMsg?.content || "";

  await repos.message.updateContent(targetMsg.id, originalContent, updatedMetadata);

  return c.json({ ok: true, messageId: targetMsg.id, eventsCount: persistedEvents.length });
});

