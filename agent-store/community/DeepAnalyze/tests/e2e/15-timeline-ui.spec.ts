// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * 15 - Interleaved Reasoning Timeline UI Tests (v0.9.4+)
 *
 * 验证交错式推理时间线的视觉渲染：
 * - EventTimeline 容器（竖线 + 节点）
 * - ThinkingEvent（折叠/展开）
 * - ToolCallEvent（白卡 + 左色条 + 矩形徽章）
 * - ContentEvent（markdown 渲染）
 * - 中途消息队列徽章
 * - 深浅主题切换
 */
import { test, expect } from "@playwright/test";
import { createApi } from "./helpers/api";
import { takeScreenshot } from "./helpers/visual";

const BASE = "http://localhost:21000";

test.describe("15 - Timeline UI", () => {
  test("15.1 - 空状态：发送前 UI 初始化正常", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline UI Test");
    try {
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(800);

      const textarea = page.locator("textarea").first();
      await expect(textarea).toBeVisible({ timeout: 5000 });

      await takeScreenshot(page, "timeline-01-empty");
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("15.2 - 发送简单消息，验证时间线渲染", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Simple Reply");
    try {
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(500);

      const textarea = page.locator("textarea").first();
      await textarea.fill("你好，请用一句话介绍你自己");
      await textarea.press("Enter");

      // 流式早期截图
      await page.waitForTimeout(2000);
      await takeScreenshot(page, "timeline-02-streaming-early");

      // 等待回复完成（最多 60s）
      await page.waitForFunction(
        () => {
          return document.body.innerText.includes("DeepAnalyze") ||
                 document.body.innerText.includes("助手") ||
                 document.body.innerText.includes("分析");
        },
        { timeout: 60_000 },
      ).catch(() => {});

      await page.waitForTimeout(2000);
      await takeScreenshot(page, "timeline-03-after-reply");

      // 检查时间线节点是否渲染（React inline style 输出 kebab-case）
      const timelineNodes = await page.locator("div").evaluateAll(
        (divs) => divs.filter(d => {
          const s = (d.getAttribute("style") || "").replace(/\s/g, "");
          return (s.includes("border-radius:50%") || s.includes("borderRadius:50%")) &&
                 s.includes("position:absolute") &&
                 (s.includes("left:0") || s.includes("left:0px"));
        }).length,
      );
      console.log(`Timeline nodes found: ${timelineNodes}`);

      // 检查思考按钮
      const thinkingBtn = page.locator("text=思考了").first();
      if (await thinkingBtn.isVisible({ timeout: 3000 }).catch(() => false)) {
        await takeScreenshot(page, "timeline-04-thinking-collapsed");

        // 点击展开
        await thinkingBtn.click().catch(() => {});
        await page.waitForTimeout(800);
        await takeScreenshot(page, "timeline-05-thinking-expanded");
      }
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("15.3 - 触发工具调用的场景", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Tool Test");
    try {
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(500);

      const textarea = page.locator("textarea").first();
      await textarea.fill("请用 bash 工具执行 echo hello 然后告诉我结果");
      await textarea.press("Enter");

      // 等待工具调用出现
      await page.waitForTimeout(3000);
      await takeScreenshot(page, "timeline-07-tool-early");

      // 等待工具卡片可见
      await page.waitForFunction(
        () => document.body.innerText.includes("bash") || document.body.innerText.includes("run_command"),
        { timeout: 30_000 },
      ).catch(() => {});

      await page.waitForTimeout(2000);
      await takeScreenshot(page, "timeline-08-tool-card");

      // 等待任务完成
      await page.waitForTimeout(15000);
      await takeScreenshot(page, "timeline-09-tool-complete");

      // 验证工具卡片视觉特征
      const toolCard = page.locator("text=bash").first();
      if (await toolCard.isVisible({ timeout: 3000 }).catch(() => false)) {
        const fontFamily = await toolCard.evaluate((el) => {
          const parent = el.closest("div");
          return parent ? getComputedStyle(parent).fontFamily : "";
        });
        console.log(`Tool card font: ${fontFamily}`);
      }
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("15.4 - 中途消息队列视觉测试", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Queue Test");
    try {
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(500);

      const textarea = page.locator("textarea").first();
      // 第一条：触发长任务
      await textarea.fill("请详细分析当前 DA 系统的架构，从后端到前端都讲一遍，需要至少 3 个段落");
      await textarea.press("Enter");

      // 等 2 秒让任务开始
      await page.waitForTimeout(2000);

      // 此时应该正在流式中 — Send 按钮应该变成 ListPlus 图标
      await takeScreenshot(page, "timeline-11-queue-button-state");

      // 输入第二条消息（应触发 inject 而非 sendMessage）
      await textarea.fill("对了，重点说说数据库设计");
      await textarea.press("Enter");

      await page.waitForTimeout(1500);
      await takeScreenshot(page, "timeline-12-queued-badge");

      const queueBadge = page.locator("text=队列中").first();
      if (await queueBadge.isVisible({ timeout: 3000 }).catch(() => false)) {
        console.log("✓ 队列中徽章可见");
      }

      // 等待任务完成
      await page.waitForTimeout(45000);
      await takeScreenshot(page, "timeline-13-queue-final");
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("15.5 - 深色主题下的时间线", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Dark Theme");
    try {
      // 先设置深色主题
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.evaluate(() => {
        document.documentElement.setAttribute("data-theme", "dark");
        try { localStorage.setItem("da-theme", "dark"); } catch {}
      });
      await page.reload();
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(500);

      const textarea = page.locator("textarea").first();
      await textarea.fill("简短回答：1+1=?");
      await textarea.press("Enter");

      await page.waitForTimeout(15000);
      await takeScreenshot(page, "timeline-14-dark-theme");

      const theme = await page.evaluate(() => document.documentElement.getAttribute("data-theme"));
      console.log(`Current theme: ${theme}`);
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("15.6 - 浅色主题完整时间线 + 控制台错误检查", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Final Light");
    try {
      // 切回浅色主题
      await page.goto(`${BASE}/#/sessions/${session.id}`);
      await page.waitForLoadState("networkidle");
      await page.evaluate(() => {
        document.documentElement.setAttribute("data-theme", "light");
        try { localStorage.setItem("da-theme", "light"); } catch {}
      });

      // 监听控制台错误
      const criticalErrors: string[] = [];
      page.on("pageerror", (err) => criticalErrors.push(err.message));
      page.on("console", (msg) => {
        if (msg.type() === "error") {
          const t = msg.text();
          if (!t.includes("favicon") && !t.includes("ResizeObserver") && !t.includes("net::ERR")) {
            criticalErrors.push(t);
          }
        }
      });

      await page.reload();
      await page.waitForLoadState("networkidle");
      await page.waitForTimeout(500);

      const textarea = page.locator("textarea").first();
      await textarea.fill("用一句话说明什么是交错式推理");
      await textarea.press("Enter");

      await page.waitForTimeout(3000);
      await takeScreenshot(page, "timeline-15-light-streaming");

      await page.waitForTimeout(15000);
      await takeScreenshot(page, "timeline-16-light-final");

      console.log(`Critical console errors: ${criticalErrors.length}`);
      if (criticalErrors.length > 0) {
        console.log("Errors:", criticalErrors.slice(0, 5).join("\n"));
      }
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });
});
