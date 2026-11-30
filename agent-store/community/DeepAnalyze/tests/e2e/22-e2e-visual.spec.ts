// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * 22 - 端到端可视化验证（模拟用户真实使用场景）
 *
 * 验证内容：
 * 1. 多轮工具调用过程中，前端实时显示交错式推理（思考→文字→工具→结果→思考→文字...）
 * 2. 刷新后 events 完整保留
 * 3. 截图验证前端显示和人眼看到的一致
 */
import { test, expect } from "@playwright/test";
import { createApi } from "./helpers/api";
import { takeScreenshot } from "./helpers/visual";

const BASE = "http://localhost:21000";

test("22 - 端到端交错式推理可视化验证", async ({ page, request }) => {
  const api = createApi(request);
  const session = await api.createSession("E2E 可视化验证");

  const allErrors: string[] = [];
  page.on("pageerror", (err) => allErrors.push(`pageerror: ${err.message}`));
  page.on("console", (msg) => {
    if (msg.type() === "error") {
      const t = msg.text();
      if (!t.includes("favicon") && !t.includes("ResizeObserver") && !t.includes("net::ERR")) {
        allErrors.push(t);
      }
    }
  });

  try {
    // 1. 打开 session
    await page.goto(`${BASE}/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
    await page.waitForTimeout(1000);

    // 2. 发送需要多轮思考+工具的消息
    const textarea = page.locator("textarea").first();
    await textarea.fill("先简短说一下你准备做什么，然后用 bash 执行 echo hello，再说一下结果");
    await textarea.press("Enter");

    // 3. 流式过程中截图（5秒后）
    await page.waitForTimeout(5000);
    await takeScreenshot(page, "e2e-01-streaming-5s");

    // 4. 流式过程中截图（15秒后）
    await page.waitForTimeout(10000);
    await takeScreenshot(page, "e2e-02-streaming-15s");

    // 5. 等完成
    await page.waitForTimeout(20000);
    await takeScreenshot(page, "e2e-03-complete");

    // 6. 检查 DOM 结构
    const domBefore = await page.evaluate(() => {
      const tl = document.querySelector("[data-event-timeline]");
      const events = tl?.getAttribute("data-events-count");
      const contents = document.querySelectorAll("[data-event-type='content']");
      const thinkings = document.querySelectorAll("[data-event-type='thinking']");
      const tools = document.querySelectorAll("[data-event-type='tool_call']");
      return {
        events,
        contents: contents.length,
        thinkings: thinkings.length,
        tools: tools.length,
        contentTexts: Array.from(contents).map(c => (c.textContent || "").trim().slice(0, 80)),
      };
    });
    console.log("=== Before refresh ===");
    console.log(JSON.stringify(domBefore, null, 2));

    // 7. 刷新页面
    await page.reload({ waitUntil: "domcontentloaded" });
    await page.waitForTimeout(3000);
    await takeScreenshot(page, "e2e-04-after-refresh");

    // 8. 检查刷新后 DOM
    const domAfter = await page.evaluate(() => {
      const tl = document.querySelector("[data-event-timeline]");
      const events = tl?.getAttribute("data-events-count");
      const contents = document.querySelectorAll("[data-event-type='content']");
      const thinkings = document.querySelectorAll("[data-event-type='thinking']");
      const tools = document.querySelectorAll("[data-event-type='tool_call']");
      return {
        events,
        contents: contents.length,
        thinkings: thinkings.length,
        tools: tools.length,
        contentTexts: Array.from(contents).map(c => (c.textContent || "").trim().slice(0, 80)),
      };
    });
    console.log("=== After refresh ===");
    console.log(JSON.stringify(domAfter, null, 2));

    // 9. 检查后端是否持久化了 events
    const msgs = await api.getMessages(session.id);
    const assistant = msgs.find(m => m.role === "assistant");
    let serverEvents = 0;
    if (assistant) {
      const meta = typeof assistant.metadata === "string"
        ? JSON.parse(assistant.metadata || "{}")
        : assistant.metadata || {};
      serverEvents = meta.events?.length || 0;
      console.log(`=== Server events: ${serverEvents} ===`);
      console.log(`draft: ${meta.draft}`);
    }

    // 10. 断言
    expect(domBefore.contents, "Should have content blocks before refresh").toBeGreaterThan(0);
    expect(domAfter.contents, "Should have content blocks after refresh").toBeGreaterThan(0);
    expect(domAfter.contents, "Content count should survive refresh").toBe(domBefore.contents);
    expect(serverEvents, "Backend should have persisted events").toBeGreaterThan(0);
    expect(allErrors.length, "No console errors").toBe(0);

    console.log(`\n✓ Content blocks: before=${domBefore.contents}, after=${domAfter.contents}`);
    console.log(`✓ Server persisted events: ${serverEvents}`);
    console.log(`✓ Console errors: ${allErrors.length}`);
  } finally {
    await api.deleteSession(session.id).catch(() => {});
  }
});
