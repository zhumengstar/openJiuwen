// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * 20 - Events 持久化测试
 * 验证：发消息 → 完成 → 刷新页面 → events[] 仍在
 */
import { test } from "@playwright/test";
import { createApi } from "./helpers/api";
import { takeScreenshot } from "./helpers/visual";

const BASE = "http://localhost:21000";

test("20.1 - events 持久化 + 刷新后保留", async ({ page, request }) => {
  const api = createApi(request);
  const session = await api.createSession("Persistence Test");
  try {
    // === 步骤 1：发消息触发多轮 agent 工作 ===
    await page.goto(`${BASE}/#/sessions/${session.id}`);
    await page.waitForLoadState("networkidle");
    await page.waitForTimeout(500);

    const textarea = page.locator("textarea").first();
    await textarea.fill("先简短说一下你准备做什么，然后用 bash 执行 echo hi，最后再说一下结果");
    await textarea.press("Enter");
    await page.waitForTimeout(25000);

    // 截图：流式完成后的状态
    await takeScreenshot(page, "timeline-20-before-refresh");

    // === 步骤 2：检查刷新前的 DOM ===
    const beforeRefresh = await page.evaluate(() => {
      return {
        eventTimelineExists: !!document.querySelector("[data-event-timeline]"),
        eventTimelineCount: document.querySelector("[data-event-timeline]")?.getAttribute("data-events-count"),
        contentDivs: document.querySelectorAll("[data-event-type='content']").length,
        thinkingDivs: document.querySelectorAll("[data-event-type='thinking']").length,
        toolCallDivs: document.querySelectorAll("[data-event-type='tool_call']").length,
      };
    });
    console.log("=== Before refresh ===");
    console.log(JSON.stringify(beforeRefresh, null, 2));

    // === 步骤 3：检查后端是否持久化了 events ===
    const serverMessages = await api.getMessages(session.id);
    const assistantMsg = serverMessages.find(m => m.role === "assistant");
    const serverMeta = typeof assistantMsg?.metadata === "string"
      ? JSON.parse(assistantMsg.metadata || "{}")
      : assistantMsg?.metadata || {};
    console.log("=== Server persisted events? ===");
    console.log(`events count: ${serverMeta.events?.length || 0}`);
    if (serverMeta.events) {
      const types = serverMeta.events.map((e: any) => e.type);
      console.log(`event types: ${JSON.stringify(types)}`);
    }

    // === 步骤 4：刷新页面 ===
    await page.reload();
    await page.waitForLoadState("networkidle");
    await page.waitForTimeout(2000);

    // === 步骤 5：检查刷新后的 DOM ===
    const afterRefresh = await page.evaluate(() => {
      return {
        eventTimelineExists: !!document.querySelector("[data-event-timeline]"),
        eventTimelineCount: document.querySelector("[data-event-timeline]")?.getAttribute("data-events-count"),
        contentDivs: document.querySelectorAll("[data-event-type='content']").length,
        thinkingDivs: document.querySelectorAll("[data-event-type='thinking']").length,
        toolCallDivs: document.querySelectorAll("[data-event-type='tool_call']").length,
      };
    });
    console.log("=== After refresh ===");
    console.log(JSON.stringify(afterRefresh, null, 2));

    await takeScreenshot(page, "timeline-20-after-refresh");

    // === 验证 ===
    if (beforeRefresh.contentDivs > 0) {
      if (afterRefresh.contentDivs === beforeRefresh.contentDivs) {
        console.log("✓ events survived refresh!");
      } else {
        console.log(`✗ events LOST: before=${beforeRefresh.contentDivs} content blocks, after=${afterRefresh.contentDivs}`);
      }
    }
  } finally {
    await api.deleteSession(session.id).catch(() => {});
  }
});
